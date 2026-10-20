//go:build linux || darwin

package main

import (
    "errors"
    "path/filepath"

    "golang.org/x/sys/unix"
)

type controllerRuntimeLock struct { descriptor int; path string; identity string; device uint64; inode uint64 }

func retainControllerRuntimeLock(path,identity string) (*controllerRuntimeLock,error) {
    if err := controllerTrustedAncestors(filepath.Dir(path)); err != nil { return nil,err }
    descriptor, err := unix.Open(path,unix.O_RDWR|unix.O_NOFOLLOW|unix.O_CLOEXEC,0)
    if err != nil { return nil,err }
    retained := &controllerRuntimeLock{descriptor:descriptor,path:path,identity:identity}
    var info unix.Stat_t
    if err := unix.Fstat(descriptor,&info); err != nil { retained.close(); return nil,err }
    retained.device = uint64(info.Dev)
    retained.inode = uint64(info.Ino)
    if err := controllerTrustedFD(descriptor,false); err != nil { retained.close(); return nil,err }
    if err := retained.current(); err != nil { retained.close(); return nil,err }
    return retained,nil
}

func (lock *controllerRuntimeLock) current() error {
    var info unix.Stat_t
    if err := unix.Lstat(lock.path,&info); err != nil { return err }
    if uint64(info.Dev) != lock.device || uint64(info.Ino) != lock.inode || uint32(info.Mode)&unix.S_IFMT != unix.S_IFREG || info.Nlink != 1 { return errors.New("Original Runtime Lock Object Changed") }
    current, err := controllerFileIdentity(lock.path)
    if err != nil { return err }
    if current != lock.identity { return errors.New("Original Runtime Lock Identity Changed") }
    return nil
}

func (lock *controllerRuntimeLock) acquire() error {
    if err := lock.current(); err != nil { return err }
    if err := unix.Flock(lock.descriptor,unix.LOCK_EX|unix.LOCK_NB); err != nil { return errors.New("Original Runtime Lock Is Still Held") }
    region := unix.Flock_t{Type:unix.F_WRLCK,Whence:0,Start:0,Len:0}
    if err := unix.FcntlFlock(uintptr(lock.descriptor),unix.F_SETLK,&region); err != nil { return errors.New("Original Runtime Owner Is Still Active") }
    return lock.current()
}

func (lock *controllerRuntimeLock) close() { unix.Close(lock.descriptor) }
