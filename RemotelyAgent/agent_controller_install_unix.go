//go:build linux || darwin

package main

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"

	"golang.org/x/sys/unix"
)

func controllerTrustedAncestors(path string) error {
	absolute, err := filepath.Abs(path)
	if err != nil { return err }
	fd, err := unix.Open("/", unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
	if err != nil { return err }
	defer func() { unix.Close(fd) }()
	current := "/"
	for _, part := range strings.Split(strings.TrimPrefix(absolute, "/"), "/") {
		if part == "" { continue }
		if err := controllerTrustedFDAt(fd, true, current); err != nil { return fmt.Errorf("%w (%q)", err, current) }
		next, err := unix.Openat(fd, part, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
		if err != nil { return err }
		unix.Close(fd)
		fd = next
		current = filepath.Join(current, part)
	}
	if err := controllerTrustedFDAt(fd, true, current); err != nil {
		return fmt.Errorf("%w (%q)", err, current)
	}
	return nil
}

func controllerTrustedFD(fd int, directory bool) error {
	return controllerTrustedFDAt(fd, directory, "")
}

func controllerTrustedFDAt(fd int, directory bool, path string) error {
	var info unix.Stat_t
	if err := unix.Fstat(fd, &info); err != nil { return err }
	kind := uint32(unix.S_IFREG)
	if directory { kind = unix.S_IFDIR }
	mode := uint32(info.Mode)
	if mode&unix.S_IFMT != kind || info.Uid != 0 && info.Uid != uint32(os.Geteuid()) || !directory && info.Nlink != 1 {
		return errors.New("Controller Storage Ownership Or File Type Is Untrusted")
	}
	if mode&0002 != 0 || mode&0020 != 0 && (!directory || !controllerPrivateGroupDirectory(fd, path, info)) {
		return errors.New("Remove Group Or Other Write Access From Controller Storage")
	}
	return controllerFileACL(fd)
}

func controllerSecurePath(path string, directory bool) error {
	if err := controllerTrustedAncestors(filepath.Dir(path)); err != nil { return err }
	flags := unix.O_RDONLY|unix.O_NOFOLLOW|unix.O_NONBLOCK|unix.O_CLOEXEC
	if directory { flags |= unix.O_DIRECTORY }
	fd, err := unix.Open(path, flags, 0)
	if err != nil { return err }
	defer unix.Close(fd)
	return controllerTrustedFD(fd, directory)
}

func controllerProtectNewPath(path string, directory bool) error {
	mode := os.FileMode(0600)
	if directory { mode = 0700 }
	if err := os.Chmod(path, mode); err != nil { return err }
	if err := controllerClearNewACL(path); err != nil { return err }
	return controllerSecurePath(path, directory)
}

func controllerSecretPath(path string) error {
	if err := controllerSecurePath(path, false); err != nil { return err }
	info, err := os.Lstat(path)
	if err != nil { return err }
	if info.Mode().Perm()&0077 != 0 { return errors.New("Controller Credentials Must Be Private") }
	fd, err := unix.Open(path,unix.O_RDONLY|unix.O_NOFOLLOW|unix.O_CLOEXEC,0)
	if err != nil { return err }
	defer unix.Close(fd)
	return controllerPrivateACL(fd)
}

func controllerFileLock(path string) (func(), error) {
	return controllerFileLockWait(path, true)
}

func controllerFileLockBusy(err error) bool {
	return errors.Is(err, unix.EWOULDBLOCK) || errors.Is(err, unix.EAGAIN)
}

func controllerFileLockWait(path string, wait bool) (func(), error) {
	if err := controllerTrustedAncestors(filepath.Dir(path)); err != nil { return nil, err }
	fd, err := unix.Open(path, unix.O_RDWR|unix.O_CREAT|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0600)
	if err != nil { return nil, err }
	if err := controllerTrustedFD(fd, false); err != nil { unix.Close(fd); return nil, err }
	deadline := time.Now().Add(10*time.Second)
	for {
		if err := unix.Flock(fd, unix.LOCK_EX|unix.LOCK_NB); err == nil { break } else if !wait || !controllerFileLockBusy(err) { unix.Close(fd); return nil, err }
		if time.Now().After(deadline) { unix.Close(fd); return nil, errors.New("Controller Installation Is Busy") }
		time.Sleep(20*time.Millisecond)
	}
	lock := unix.Flock_t{Type:unix.F_WRLCK, Whence:0, Start:0, Len:0}
	if err := unix.FcntlFlock(uintptr(fd), unix.F_SETLK, &lock); err != nil { unix.Close(fd); return nil, errors.New("Controller Owner Is Still Active") }
	return func() { unix.Close(fd) }, nil
}

func syncControllerDirectory(path string) error {
	fd, err := unix.Open(path, unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
	if err != nil { return err }
	defer unix.Close(fd)
	return unix.Fsync(fd)
}

func replaceControllerFile(source, destination string) error {
	if err := os.Rename(source, destination); err != nil { return err }
	return syncControllerDirectory(filepath.Dir(destination))
}


func moveControllerPayload(source, destination string) error {
	return os.Rename(source, destination)
}

func controllerPayloadMode(path string, executable, initialize bool) error {
	mode := os.FileMode(0600)
	if executable { mode = 0700 }
	if initialize { if err := os.Chmod(path,mode); err != nil { return err } }
	info, err := os.Lstat(path)
	if err != nil { return err }
	if !info.Mode().IsRegular() || info.Mode().Perm() != mode { return errors.New("Controller Payload Permissions Changed") }
	return controllerSecurePath(path,false)
}

func controllerPrivateRoot(path string) error {
	if err := controllerSecurePath(path,true); err != nil { return err }
	info, err := os.Lstat(path)
	if err != nil { return err }
	if info.Mode().Perm()&0077 != 0 { return errors.New("Controller Storage Must Be Private") }
	fd, err := unix.Open(path,unix.O_RDONLY|unix.O_DIRECTORY|unix.O_NOFOLLOW|unix.O_CLOEXEC,0)
	if err != nil { return err }
	defer unix.Close(fd)
	return controllerPrivateACL(fd)
}

func controllerSelectionStorage(root,java,release string,layout *controllerAccountLayout) ([]controllerStorageIdentity,error) { return nil,nil }
