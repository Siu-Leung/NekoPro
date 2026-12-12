package neko_log

import (
	"fmt"
	"io"
	"log"
	"os"
	"runtime"
	"sync"
	"sync/atomic"

	"github.com/matsuridayo/libneko/neko_common"
	"github.com/matsuridayo/libneko/syscallw"
)

var LogWriter *logWriter
var LogWriterDisable = false
var TruncateOnStart = true
var NB4AGuiLogWriter io.Writer
var MaxLogFiles = 3

var (
	setupMu           sync.Mutex
	logWriterPtr      atomic.Pointer[logWriter]
	logWriterDisabled atomic.Bool
)

// GetLogWriter returns the initialized log writer safely across goroutines.
func GetLogWriter() *logWriter {
	if w := logWriterPtr.Load(); w != nil {
		return w
	}
	setupMu.Lock()
	defer setupMu.Unlock()
	return LogWriter
}

// SetLogWriterDisable updates the log disable flag safely across goroutines.
func SetLogWriterDisable(disabled bool) {
	setupMu.Lock()
	LogWriterDisable = disabled
	logWriterDisabled.Store(disabled)
	setupMu.Unlock()
}

func isLogWriterDisabled() bool {
	return logWriterDisabled.Load()
}

func SetupLog(maxSize int, path string) (err error) {
	setupMu.Lock()
	defer setupMu.Unlock()
	if LogWriter != nil {
		logWriterPtr.Store(LogWriter)
		return
	}
	if maxSize <= 0 {
		maxSize = 16 << 20
	}

	redirectStderr := false
	var (
		f        *os.File
		lockFile *os.File
	)
	if path != "" {
		if lf, lockErr := os.OpenFile(path+".lock", os.O_RDWR|os.O_CREATE, 0600); lockErr == nil {
			lockFile = lf
		}
	}
	unlockStartup := func() {}
	if TruncateOnStart && lockFile != nil {
		lockFd := int(lockFile.Fd())
		_ = syscallw.Flock(lockFd, syscallw.LOCK_EX)
		unlockStartup = func() {
			_ = syscallw.Flock(lockFd, syscallw.LOCK_UN)
		}
	}
	f, err = os.OpenFile(path, os.O_RDWR|os.O_APPEND|os.O_CREATE, 0600)
	if err == nil {
		if TruncateOnStart {
			if lockFile == nil {
				fd := int(f.Fd())
				_ = syscallw.Flock(fd, syscallw.LOCK_EX)
				unlockStartup = func() {
					if f != nil {
						_ = syscallw.Flock(int(f.Fd()), syscallw.LOCK_UN)
					}
				}
			}
			if size, seekErr := f.Seek(0, io.SeekEnd); seekErr == nil && size > int64(maxSize) {
				if _, seekBackErr := f.Seek(-int64(maxSize), io.SeekEnd); seekBackErr == nil {
					oldBytes, readErr := io.ReadAll(io.LimitReader(f, int64(maxSize)))
					if readErr == nil {
						if runtime.GOOS == "windows" {
							_ = f.Close()
							_ = os.Remove(path)
							f, err = os.OpenFile(path, os.O_RDWR|os.O_APPEND|os.O_CREATE, 0600)
						} else {
							err = f.Truncate(0)
							if err == nil {
								_, err = f.Seek(0, io.SeekStart)
							}
						}
						if err == nil {
							_, err = f.Write(oldBytes)
						}
					}
				}
			}
		}
		unlockStartup()
		unlockStartup = func() {}
		if err == nil && neko_common.RunMode == neko_common.RunMode_NekoBoxForAndroid {
			// redirect stderr
			if int(f.Fd()) != int(os.Stderr.Fd()) {
				_ = syscallw.Dup3(int(f.Fd()), int(os.Stderr.Fd()), 0)
			}
			redirectStderr = true
		}
	}
	unlockStartup()

	if err != nil {
		if f != nil {
			_ = f.Close()
		}
		if lockFile != nil {
			_ = lockFile.Close()
		}
		err = fmt.Errorf("error open log: %v", err)
		log.Println(err)
		return err
	}

	lw := &logWriter{
		path:           path,
		maxSize:        int64(maxSize),
		maxFiles:       MaxLogFiles,
		file:           f,
		lockFile:       lockFile,
		redirectStderr: redirectStderr,
	}
	if neko_common.RunMode == neko_common.RunMode_NekoBoxForAndroid {
		lw.writers = []io.Writer{NB4AGuiLogWriter, f}
	} else {
		lw.writers = []io.Writer{os.Stdout, f}
	}
	LogWriter = lw
	logWriterPtr.Store(lw)
	// setup std log
	log.SetFlags(log.LstdFlags | log.LUTC)
	log.SetOutput(lw)

	return
}

type logWriter struct {
	writers        []io.Writer
	path           string
	maxSize        int64
	maxFiles       int
	file           *os.File
	lockFile       *os.File
	redirectStderr bool
	mu             sync.Mutex
	closed         bool
}

func (w *logWriter) lockProcessLocked() func() {
	if w.path == "" {
		return func() {}
	}
	if w.lockFile == nil {
		lf, err := os.OpenFile(w.path+".lock", os.O_RDWR|os.O_CREATE, 0600)
		if err != nil {
			return func() {}
		}
		w.lockFile = lf
	}
	fd := int(w.lockFile.Fd())
	_ = syscallw.Flock(fd, syscallw.LOCK_EX)
	return func() {
		_ = syscallw.Flock(fd, syscallw.LOCK_UN)
	}
}

func (w *logWriter) ensureActiveFileLocked() error {
	if w.path == "" {
		if w.file == nil {
			return os.ErrInvalid
		}
		return nil
	}
	if w.file != nil {
		curStat, err1 := w.file.Stat()
		pathStat, err2 := os.Stat(w.path)
		if err1 == nil && err2 == nil && os.SameFile(curStat, pathStat) {
			return nil
		}
		// Another process rotated or replaced w.path: reopen the current path.
		oldFile := w.file
		file, err := os.OpenFile(w.path, os.O_RDWR|os.O_APPEND|os.O_CREATE, 0600)
		if err != nil {
			return err
		}
		w.file = file
		w.replaceWriterLocked(oldFile, file)
		w.dupStderrLocked(file)
		_ = oldFile.Close()
		return nil
	}
	file, err := os.OpenFile(w.path, os.O_RDWR|os.O_APPEND|os.O_CREATE, 0600)
	if err != nil {
		return err
	}
	w.file = file
	w.dupStderrLocked(file)
	return nil
}

func (w *logWriter) Write(p []byte) (int, error) {
	if w == nil {
		return len(p), nil
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.closed {
		return 0, os.ErrClosed
	}
	if isLogWriterDisabled() {
		return len(p), nil
	}

	wroteFile := false
	for _, dst := range w.writers {
		if dst == nil {
			continue
		}
		if w.file != nil {
			if f, ok := dst.(*os.File); ok && f == w.file {
				if err := w.writeFileLocked(p); err != nil {
					return 0, err
				}
				wroteFile = true
				continue
			}
		}
		n, err := dst.Write(p)
		if err != nil {
			return n, err
		}
		if n != len(p) {
			return n, io.ErrShortWrite
		}
	}

	if !wroteFile && (w.file != nil || w.path != "") {
		if err := w.writeFileLocked(p); err != nil {
			return 0, err
		}
	}

	return len(p), nil
}

func (w *logWriter) replaceWriterLocked(oldFile, newFile *os.File) []int {
	var indices []int
	if oldFile == nil {
		return indices
	}
	for i, dst := range w.writers {
		if dst == oldFile {
			if newFile != nil {
				w.writers[i] = newFile
			} else {
				w.writers[i] = nil
			}
			indices = append(indices, i)
		}
	}
	return indices
}

func (w *logWriter) dupStderrLocked(file *os.File) {
	if !w.redirectStderr || file == nil {
		return
	}
	if int(file.Fd()) != int(os.Stderr.Fd()) {
		_ = syscallw.Dup3(int(file.Fd()), int(os.Stderr.Fd()), 0)
	}
}

func (w *logWriter) writeFileLocked(p []byte) error {
	unlock := w.lockProcessLocked()
	defer unlock()

	if err := w.ensureActiveFileLocked(); err != nil {
		return err
	}
	if w.maxSize <= 0 {
		_, err := w.file.Write(p)
		return err
	}
	for len(p) > 0 {
		size, err := w.file.Seek(0, io.SeekEnd)
		if err != nil {
			return err
		}
		if size >= w.maxSize {
			if err := w.rotateLocked(); err != nil {
				return err
			}
			size = 0
		}
		part := p
		if remaining := w.maxSize - size; int64(len(part)) > remaining {
			part = part[:remaining]
		}
		n, err := w.file.Write(part)
		if err != nil {
			return err
		}
		if n != len(part) {
			return io.ErrShortWrite
		}
		p = p[n:]
	}
	return nil
}

func (w *logWriter) rotateLocked() error {
	oldFile := w.file
	replacedIdx := w.replaceWriterLocked(oldFile, nil)
	w.file = nil
	if oldFile != nil {
		if err := oldFile.Close(); err != nil {
			return err
		}
	}
	if w.maxFiles < 1 {
		w.maxFiles = 1
	}
	if w.maxFiles == 1 {
		if err := os.Remove(w.path); err != nil && !os.IsNotExist(err) {
			return err
		}
	} else {
		for i := w.maxFiles - 2; i >= 1; i-- {
			oldPath := fmt.Sprintf("%s.%d", w.path, i)
			newPath := fmt.Sprintf("%s.%d", w.path, i+1)
			if err := os.Rename(oldPath, newPath); err != nil && !os.IsNotExist(err) {
				return err
			}
		}
		if err := os.Rename(w.path, w.path+".1"); err != nil && !os.IsNotExist(err) {
			return err
		}
	}
	file, err := os.OpenFile(w.path, os.O_RDWR|os.O_APPEND|os.O_CREATE, 0600)
	if err != nil {
		return err
	}
	w.file = file
	for _, i := range replacedIdx {
		w.writers[i] = file
	}
	w.dupStderrLocked(file)
	return nil
}

func (w *logWriter) Truncate() {
	if w == nil {
		return
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.closed || w.file == nil {
		return
	}
	unlock := w.lockProcessLocked()
	defer unlock()
	if err := w.ensureActiveFileLocked(); err != nil {
		return
	}
	_ = w.file.Truncate(0)
	_, _ = w.file.Seek(0, io.SeekStart)
	if w.path != "" {
		limit := w.maxFiles
		if MaxLogFiles > limit {
			limit = MaxLogFiles
		}
		for i := 1; i <= limit; i++ {
			_ = os.Remove(fmt.Sprintf("%s.%d", w.path, i))
		}
	}
}

func (w *logWriter) Close() error {
	if w == nil {
		return nil
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.closed {
		return nil
	}
	w.closed = true
	var firstErr error
	if w.file != nil {
		oldFile := w.file
		w.file = nil
		w.replaceWriterLocked(oldFile, nil)
		firstErr = oldFile.Close()
	}
	if w.lockFile != nil {
		if err := w.lockFile.Close(); err != nil && firstErr == nil {
			firstErr = err
		}
		w.lockFile = nil
	}
	return firstErr
}
