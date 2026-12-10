//go:build !windows && !darwin

package syscallw

import "syscall"

func Flock(fd int, how int) (err error) {
	for {
		err = syscall.Flock(fd, how)
		if err != syscall.EINTR {
			return err
		}
	}
}

func Dup3(oldfd int, newfd int, flags int) (err error) {
	return syscall.Dup3(oldfd, newfd, flags)
}
