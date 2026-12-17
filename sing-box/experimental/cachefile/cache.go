package cachefile

import (
	"bytes"
	"context"
	"errors"
	"net/netip"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/bbolt"
	bboltErrors "github.com/sagernet/bbolt/errors"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/experimental/deprecated"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	"github.com/sagernet/sing/service/filemanager"
)

var (
	bucketSelected = []byte("selected")
	bucketExpand   = []byte("group_expand")
	bucketMode     = []byte("clash_mode")
	bucketRuleSet  = []byte("rule_set")

	bucketNameList = []string{
		string(bucketSelected),
		string(bucketExpand),
		string(bucketMode),
		string(bucketRuleSet),
		string(bucketRDRC),
		string(bucketDNSCache),
	}

	cacheIDDefault = []byte("default")
)

var _ adapter.CacheFile = (*CacheFile)(nil)

type CacheFile struct {
	ctx                context.Context
	logger             logger.Logger
	path               string
	cacheID            []byte
	cacheIDText        string
	storeFakeIP        bool
	storeRDRC          bool
	storeDNS           bool
	disableExpire      bool
	rdrcTimeout        time.Duration
	optimisticTimeout  time.Duration
	DB                 *bbolt.DB
	dbAccess           sync.RWMutex
	closed             bool
	closeState         *cacheCloseState
	closeDB            func(*bbolt.DB) error
	cleanupCancel      context.CancelFunc
	saveFakeIPAccess   sync.RWMutex
	saveFakeIPWriteMu  sync.Mutex
	fakeIPGen          atomic.Uint64
	saveDomain         map[netip.Addr]string
	saveAddress4       map[string]netip.Addr
	saveAddress6       map[string]netip.Addr
	saveRDRCAccess     sync.RWMutex
	rdrcGen            atomic.Uint64
	saveRDRC           map[saveCacheKey]uint64
	saveDNSCacheAccess sync.RWMutex
	dnsCacheGen        atomic.Uint64
	saveDNSCache       map[saveCacheKey]saveDNSCacheEntry
}

type cacheCloseState struct {
	done chan struct{}
	err  error
}

type saveCacheKey struct {
	TransportName string
	QuestionName  string
	QType         uint16
}

type saveDNSCacheEntry struct {
	rawMessage []byte
	expireAt   time.Time
	sequence   uint64
	generation uint64
	saving     bool
}

func New(ctx context.Context, logger logger.Logger, options option.CacheFileOptions) *CacheFile {
	var path string
	if options.Path != "" {
		path = options.Path
	} else {
		path = "cache.db"
	}
	var cacheIDBytes []byte
	if options.CacheID != "" {
		cacheIDBytes = append([]byte{0}, []byte(options.CacheID)...)
	}
	if options.StoreRDRC {
		deprecated.Report(ctx, deprecated.OptionStoreRDRC)
	}
	var rdrcTimeout time.Duration
	if options.StoreRDRC {
		if options.RDRCTimeout > 0 {
			rdrcTimeout = time.Duration(options.RDRCTimeout)
		} else {
			rdrcTimeout = 7 * 24 * time.Hour
		}
	}
	return &CacheFile{
		ctx:          ctx,
		logger:       logger,
		path:         filemanager.BasePath(ctx, path),
		cacheID:      cacheIDBytes,
		cacheIDText:  options.CacheID,
		storeFakeIP:  options.StoreFakeIP,
		storeRDRC:    options.StoreRDRC,
		storeDNS:     options.StoreDNS,
		rdrcTimeout:  rdrcTimeout,
		saveDomain:   make(map[netip.Addr]string),
		saveAddress4: make(map[string]netip.Addr),
		saveAddress6: make(map[string]netip.Addr),
		saveRDRC:     make(map[saveCacheKey]uint64),
		saveDNSCache: make(map[saveCacheKey]saveDNSCacheEntry),
	}
}

func (c *CacheFile) Name() string {
	return "cache-file"
}

func (c *CacheFile) Dependencies() []string {
	return nil
}

func (c *CacheFile) CacheID() string {
	return c.cacheIDText
}

func (c *CacheFile) SetOptimisticTimeout(timeout time.Duration) {
	c.optimisticTimeout = timeout
}

func (c *CacheFile) SetDisableExpire(disableExpire bool) {
	c.disableExpire = disableExpire
}

func (c *CacheFile) Start(stage adapter.StartStage, scope *adapter.Scope) error {
	switch stage {
	case adapter.StartStateInitialize:
		err := c.start()
		if err != nil {
			return err
		}
		if scope != nil {
			scope.Add(c.Close)
		}
	case adapter.StartStateStart:
		parentCtx := c.ctx
		if scope != nil {
			parentCtx = scope.Context()
		}
		c.startCacheCleanup(parentCtx)
	}
	return nil
}

func (c *CacheFile) Close() error {
	c.dbAccess.Lock()
	if c.closed {
		state := c.closeState
		c.dbAccess.Unlock()
		if state != nil {
			<-state.done
			return state.err
		}
		return nil
	}
	c.closed = true
	state := &cacheCloseState{done: make(chan struct{})}
	c.closeState = state
	cancel := c.cleanupCancel
	c.cleanupCancel = nil
	db := c.DB
	c.DB = nil
	closeDB := c.closeDB
	c.invalidatePendingCaches()
	c.dbAccess.Unlock()

	defer close(state.done)
	if cancel != nil {
		cancel()
	}
	if db == nil {
		return nil
	}
	if closeDB != nil {
		state.err = closeDB(db)
	} else {
		state.err = db.Close()
	}
	return state.err
}

func (c *CacheFile) invalidatePendingCaches() {
	c.saveDNSCacheAccess.Lock()
	c.dnsCacheGen.Add(1)
	clear(c.saveDNSCache)
	c.saveDNSCacheAccess.Unlock()

	c.saveRDRCAccess.Lock()
	c.rdrcGen.Add(1)
	clear(c.saveRDRC)
	c.saveRDRCAccess.Unlock()

	c.saveFakeIPAccess.Lock()
	c.fakeIPGen.Add(1)
	clear(c.saveDomain)
	clear(c.saveAddress4)
	clear(c.saveAddress6)
	c.saveFakeIPAccess.Unlock()
}

func (c *CacheFile) startCacheCleanup(parentCtx context.Context) {
	if !c.storeDNS && !c.storeRDRC {
		return
	}
	if parentCtx == nil {
		parentCtx = context.Background()
	}
	c.dbAccess.Lock()
	if c.closed {
		c.dbAccess.Unlock()
		return
	}
	if c.cleanupCancel != nil {
		c.cleanupCancel()
	}
	cleanupCtx, cancel := context.WithCancel(parentCtx)
	c.cleanupCancel = cancel
	c.dbAccess.Unlock()

	if c.storeDNS {
		c.clearRDRC()
		c.cleanupDNSCache()
		interval := c.optimisticTimeout / 2
		if interval <= 0 {
			interval = time.Hour
		}
		go c.loopCacheCleanup(cleanupCtx, interval, c.cleanupDNSCache)
	} else if c.storeRDRC {
		c.cleanupRDRC()
		interval := c.rdrcTimeout / 2
		if interval <= 0 {
			interval = time.Hour
		}
		go c.loopCacheCleanup(cleanupCtx, interval, c.cleanupRDRC)
	}
}

func (c *CacheFile) start() error {
	const fileMode = 0o666
	cacheFile, err := filemanager.OpenFile(c.ctx, c.path, os.O_RDWR|os.O_CREATE, fileMode)
	if err != nil {
		return err
	}
	cacheFile.Close()
	options := bbolt.Options{Timeout: time.Second}
	var db *bbolt.DB
	for range 10 {
		db, err = bbolt.Open(c.path, fileMode, &options)
		if err == nil {
			err = checkDatabase(db)
			if err == nil {
				break
			}
			db.Close()
		} else if errors.Is(err, bboltErrors.ErrTimeout) {
			continue
		} else if !E.IsMulti(err, bboltErrors.ErrInvalid, bboltErrors.ErrChecksum, bboltErrors.ErrVersionMismatch) {
			time.Sleep(100 * time.Millisecond)
			continue
		}
		c.logger.Error("database corrupted: ", err, ": resetting")
		rmErr := filemanager.Remove(c.ctx, c.path)
		if rmErr != nil {
			return E.Errors(err, E.Cause(rmErr, "reset database"))
		}
	}
	if err != nil {
		return err
	}
	err = filemanager.Chown(c.ctx, c.path)
	if err != nil {
		db.Close()
		return E.Cause(err, "platform chown")
	}
	err = db.Batch(func(tx *bbolt.Tx) error {
		var deleteRootBuckets [][]byte
		err := tx.ForEach(func(name []byte, b *bbolt.Bucket) error {
			if len(name) > 0 && name[0] == 0 {
				isCurrentCacheID := bytes.Equal(name, c.cacheID)
				var deleteSubBuckets [][]byte
				err := b.ForEachBucket(func(k []byte) error {
					bucketName := string(k)
					isFakeIPBucket := strings.HasPrefix(bucketName, fakeipBucketPrefix)
					if !(common.Contains(bucketNameList, bucketName) || isFakeIPBucket) {
						deleteSubBuckets = append(deleteSubBuckets, append([]byte(nil), k...))
					} else if isFakeIPBucket && isCurrentCacheID && !c.storeFakeIP {
						deleteSubBuckets = append(deleteSubBuckets, append([]byte(nil), k...))
					}
					return nil
				})
				if err != nil {
					return err
				}
				for _, k := range deleteSubBuckets {
					_ = b.DeleteBucket(k)
				}
			} else {
				bucketName := string(name)
				isFakeIPBucket := strings.HasPrefix(bucketName, fakeipBucketPrefix)
				if !(common.Contains(bucketNameList, bucketName) || isFakeIPBucket) {
					deleteRootBuckets = append(deleteRootBuckets, append([]byte(nil), name...))
				} else if isFakeIPBucket && c.cacheID == nil && !c.storeFakeIP {
					deleteRootBuckets = append(deleteRootBuckets, append([]byte(nil), name...))
				}
			}
			return nil
		})
		if err != nil {
			return err
		}
		for _, name := range deleteRootBuckets {
			_ = tx.DeleteBucket(name)
		}
		return nil
	})
	if err != nil {
		db.Close()
		return err
	}
	c.dbAccess.Lock()
	c.DB = db
	c.closed = false
	c.closeState = nil
	c.dbAccess.Unlock()
	return nil
}

func checkDatabase(db *bbolt.DB) error {
	return db.View(func(tx *bbolt.Tx) error {
		var checkErr error
		for txErr := range tx.Check() {
			if checkErr == nil {
				checkErr = txErr
			}
		}
		return checkErr
	})
}

func (c *CacheFile) database() *bbolt.DB {
	c.dbAccess.RLock()
	defer c.dbAccess.RUnlock()
	if c.closed {
		return nil
	}
	return c.DB
}

func (c *CacheFile) view(fn func(tx *bbolt.Tx) error) (err error) {
	c.dbAccess.RLock()
	db := c.DB
	if c.closed || db == nil {
		c.dbAccess.RUnlock()
		return bboltErrors.ErrDatabaseNotOpen
	}
	var panicReason any
	func() {
		defer c.dbAccess.RUnlock()
		defer func() {
			panicReason = recover()
		}()
		err = db.View(fn)
	}()
	if panicReason != nil {
		c.resetDB(db, panicReason)
		return E.New("database corrupted: ", panicReason)
	}
	return err
}

func (c *CacheFile) batch(fn func(tx *bbolt.Tx) error) (err error) {
	c.dbAccess.RLock()
	db := c.DB
	if c.closed || db == nil {
		c.dbAccess.RUnlock()
		return bboltErrors.ErrDatabaseNotOpen
	}
	var panicReason any
	func() {
		defer c.dbAccess.RUnlock()
		defer func() {
			panicReason = recover()
		}()
		err = db.Batch(fn)
	}()
	if panicReason != nil {
		c.resetDB(db, panicReason)
		return E.New("database corrupted: ", panicReason)
	}
	var panicErr bbolt.PanickedError
	if errors.As(err, &panicErr) {
		c.resetDB(db, panicErr.Reason)
		return E.New("database corrupted: ", panicErr.Reason)
	}
	return err
}

func (c *CacheFile) update(fn func(tx *bbolt.Tx) error) (err error) {
	c.dbAccess.RLock()
	db := c.DB
	if c.closed || db == nil {
		c.dbAccess.RUnlock()
		return bboltErrors.ErrDatabaseNotOpen
	}
	var panicReason any
	func() {
		defer c.dbAccess.RUnlock()
		defer func() {
			panicReason = recover()
		}()
		err = db.Update(fn)
	}()
	if panicReason != nil {
		c.resetDB(db, panicReason)
		return E.New("database corrupted: ", panicReason)
	}
	return err
}

func (c *CacheFile) resetDB(failedDB *bbolt.DB, reason any) {
	c.dbAccess.Lock()
	defer c.dbAccess.Unlock()
	if c.closed || c.DB != failedDB {
		return
	}
	c.logger.Error("database corrupted: ", reason, ": resetting")
	c.invalidatePendingCaches()
	failedDB.Close()
	err := filemanager.Remove(c.ctx, c.path)
	if err != nil {
		c.logger.Error(E.Cause(err, "reset database"))
		c.DB = nil
		return
	}
	db, err := bbolt.Open(c.path, 0o666, &bbolt.Options{Timeout: time.Second})
	if err != nil {
		c.logger.Error(E.Cause(err, "reset database"))
		c.DB = nil
		return
	}
	_ = filemanager.Chown(c.ctx, c.path)
	c.DB = db
}

func (c *CacheFile) StoreFakeIP() bool {
	return c.storeFakeIP
}

func (c *CacheFile) LoadMode() string {
	var mode string
	c.view(func(t *bbolt.Tx) error {
		bucket := t.Bucket(bucketMode)
		if bucket == nil {
			return nil
		}
		var modeBytes []byte
		if len(c.cacheID) > 0 {
			modeBytes = bucket.Get(c.cacheID)
		} else {
			modeBytes = bucket.Get(cacheIDDefault)
		}
		mode = string(modeBytes)
		return nil
	})
	return mode
}

func (c *CacheFile) StoreMode(mode string) error {
	return c.batch(func(t *bbolt.Tx) error {
		bucket, err := t.CreateBucketIfNotExists(bucketMode)
		if err != nil {
			return err
		}
		if len(c.cacheID) > 0 {
			return bucket.Put(c.cacheID, []byte(mode))
		} else {
			return bucket.Put(cacheIDDefault, []byte(mode))
		}
	})
}

func (c *CacheFile) bucket(t *bbolt.Tx, key []byte) *bbolt.Bucket {
	if c.cacheID == nil {
		return t.Bucket(key)
	}
	bucket := t.Bucket(c.cacheID)
	if bucket == nil {
		return nil
	}
	return bucket.Bucket(key)
}

func (c *CacheFile) createBucket(t *bbolt.Tx, key []byte) (*bbolt.Bucket, error) {
	if c.cacheID == nil {
		return t.CreateBucketIfNotExists(key)
	}
	bucket, err := t.CreateBucketIfNotExists(c.cacheID)
	if bucket == nil {
		return nil, err
	}
	return bucket.CreateBucketIfNotExists(key)
}

func (c *CacheFile) deleteBucket(t *bbolt.Tx, key []byte) error {
	if c.cacheID == nil {
		if t.Bucket(key) == nil {
			return nil
		}
		return t.DeleteBucket(key)
	}
	bucket := t.Bucket(c.cacheID)
	if bucket == nil || bucket.Bucket(key) == nil {
		return nil
	}
	return bucket.DeleteBucket(key)
}

func (c *CacheFile) LoadSelected(group string) string {
	var selected string
	c.view(func(t *bbolt.Tx) error {
		bucket := c.bucket(t, bucketSelected)
		if bucket == nil {
			return nil
		}
		selectedBytes := bucket.Get([]byte(group))
		if len(selectedBytes) > 0 {
			selected = string(selectedBytes)
		}
		return nil
	})
	return selected
}

func (c *CacheFile) StoreSelected(group, selected string) error {
	return c.batch(func(t *bbolt.Tx) error {
		bucket, err := c.createBucket(t, bucketSelected)
		if err != nil {
			return err
		}
		return bucket.Put([]byte(group), []byte(selected))
	})
}

func (c *CacheFile) LoadGroupExpand(group string) (isExpand bool, loaded bool) {
	c.view(func(t *bbolt.Tx) error {
		bucket := c.bucket(t, bucketExpand)
		if bucket == nil {
			return nil
		}
		expandBytes := bucket.Get([]byte(group))
		if len(expandBytes) == 1 {
			isExpand = expandBytes[0] == 1
			loaded = true
		}
		return nil
	})
	return
}

func (c *CacheFile) StoreGroupExpand(group string, isExpand bool) error {
	return c.batch(func(t *bbolt.Tx) error {
		bucket, err := c.createBucket(t, bucketExpand)
		if err != nil {
			return err
		}
		if isExpand {
			return bucket.Put([]byte(group), []byte{1})
		} else {
			return bucket.Put([]byte(group), []byte{0})
		}
	})
}

func (c *CacheFile) LoadRuleSet(tag string) *adapter.SavedBinary {
	var savedSet adapter.SavedBinary
	err := c.view(func(t *bbolt.Tx) error {
		bucket := c.bucket(t, bucketRuleSet)
		if bucket == nil {
			return os.ErrNotExist
		}
		setBinary := bucket.Get([]byte(tag))
		if len(setBinary) == 0 {
			return os.ErrInvalid
		}
		return savedSet.UnmarshalBinary(setBinary)
	})
	if err != nil {
		return nil
	}
	return &savedSet
}

func (c *CacheFile) SaveRuleSet(tag string, set *adapter.SavedBinary) error {
	return c.batch(func(t *bbolt.Tx) error {
		bucket, err := c.createBucket(t, bucketRuleSet)
		if err != nil {
			return err
		}
		setBinary, err := set.MarshalBinary()
		if err != nil {
			return err
		}
		return bucket.Put([]byte(tag), setBinary)
	})
}
