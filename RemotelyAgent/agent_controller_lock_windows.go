package main

import (
    "errors"
    "path/filepath"

    "golang.org/x/sys/windows"
)

type controllerRuntimeLock struct { handle windows.Handle; path string; identity string; volume uint32; high uint32; low uint32; locked bool; overlap windows.Overlapped }

func retainControllerRuntimeLock(path,identity string) (*controllerRuntimeLock,error) {
    if err := controllerTrustedAncestors(filepath.Dir(path)); err != nil { return nil,err }
    handle, err := windows.CreateFile(windows.StringToUTF16Ptr(path),windows.GENERIC_READ|windows.GENERIC_WRITE,windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE,nil,windows.OPEN_EXISTING,windows.FILE_FLAG_OPEN_REPARSE_POINT,0)
    if err != nil { return nil,err }
    retained := &controllerRuntimeLock{handle:handle,path:path,identity:identity}
    var info windows.ByHandleFileInformation
    if err := windows.GetFileInformationByHandle(handle,&info); err != nil { retained.close(); return nil,err }
    if info.FileAttributes&(windows.FILE_ATTRIBUTE_DIRECTORY|windows.FILE_ATTRIBUTE_REPARSE_POINT) != 0 || info.NumberOfLinks != 1 { retained.close(); return nil,errors.New("Original Runtime Lock Is Not A Unique Regular File") }
    retained.volume,retained.high,retained.low = info.VolumeSerialNumber,info.FileIndexHigh,info.FileIndexLow
    if controllerWindowsLegacy != nil && path == filepath.Join(controllerWindowsLegacy.layout.RuntimePath, "service.lock") {
        descriptor, err := controllerWindowsDescriptor(handle)
        if err != nil { retained.close(); return nil, err }
        owner, _, err := descriptor.Owner()
        if err != nil || owner.String() != controllerCurrentAccountID() || info.FileSizeHigh != 0 || info.FileSizeLow != 0 { retained.close(); return nil, errors.New("Original Runtime Lock Account Or Empty Content Changed") }
    } else if err := controllerSecurePath(path,false); err != nil { retained.close(); return nil,err }
    if err := retained.current(); err != nil { retained.close(); return nil,err }
    return retained,nil
}

func (lock *controllerRuntimeLock) current() error {
    var info windows.ByHandleFileInformation
    if err := windows.GetFileInformationByHandle(lock.handle,&info); err != nil { return err }
    if info.VolumeSerialNumber != lock.volume || info.FileIndexHigh != lock.high || info.FileIndexLow != lock.low || info.NumberOfLinks != 1 { return errors.New("Original Runtime Lock Object Changed") }
    identity, err := controllerFileIdentity(lock.path)
    if err != nil { return err }
    if identity != lock.identity { return errors.New("Original Runtime Lock Identity Changed") }
    return nil
}

func (lock *controllerRuntimeLock) acquire() error {
    if err := lock.current(); err != nil { return err }
    if err := windows.LockFileEx(lock.handle,windows.LOCKFILE_EXCLUSIVE_LOCK|windows.LOCKFILE_FAIL_IMMEDIATELY,0,1,0,&lock.overlap); err != nil { return errors.New("Original Runtime Owner Is Still Active") }
    lock.locked = true
    return lock.current()
}

func (lock *controllerRuntimeLock) close() {
    if lock.locked { windows.UnlockFileEx(lock.handle,0,1,0,&lock.overlap) }
    windows.CloseHandle(lock.handle)
}
