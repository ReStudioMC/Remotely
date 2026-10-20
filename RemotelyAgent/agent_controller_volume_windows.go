package main

import (
    "encoding/hex"
    "errors"
    "path/filepath"
    "strconv"
    "strings"
    "unsafe"

    "golang.org/x/sys/windows"
)

func controllerWindowsFinalPath(handle windows.Handle, kind uint32) (string,error) {
    buffer := make([]uint16,32768)
    length, err := windows.GetFinalPathNameByHandle(handle,&buffer[0],uint32(len(buffer)),kind)
    if err != nil { return "",err }
    if length == 0 || length >= uint32(len(buffer)) { return "",errors.New("Controller Storage Canonical Path Is Unavailable") }
    return windows.UTF16ToString(buffer[:length]),nil
}

func controllerWindowsVolumePath(handle windows.Handle,path string) (*controllerStorageIdentity,error) {
    absolute, err := filepath.Abs(path)
    if err != nil { return nil,err }
    drive := filepath.VolumeName(absolute)
    if len(drive) != 2 || drive[1] != ':' { return nil,controllerUnavailable("WINDOWS_LOCAL_STORAGE","Controller Storage Requires A Globally Mounted Local Drive") }
    mount := drive+`\`
    guidPath, err := controllerWindowsFinalPath(handle,1)
    if err != nil { return nil,controllerUnavailable("WINDOWS_VOLUME_IDENTITY","Controller Storage Must Expose A Local Volume GUID") }
    end := strings.Index(guidPath,`}\`)
    if !strings.HasPrefix(strings.ToLower(guidPath),`\\?\volume{`) || end < 11 { return nil,errors.New("Controller Storage Volume GUID Is Invalid") }
    guid := guidPath[:end+2]
    if windows.GetDriveType(windows.StringToUTF16Ptr(guid)) != windows.DRIVE_FIXED { return nil,controllerUnavailable("WINDOWS_FIXED_VOLUME","Controller Storage Requires A Fixed Local Volume") }
    mounts := make([]uint16,32768)
    var needed uint32
    if err := windows.GetVolumePathNamesForVolumeName(windows.StringToUTF16Ptr(guid),&mounts[0],uint32(len(mounts)),&needed); err != nil { return nil,err }
    if needed == 0 || needed > uint32(len(mounts)) { return nil,errors.New("Controller Volume Mount Inventory Is Invalid") }
    registered := false
    for offset := 0; offset < int(needed) && mounts[offset] != 0; {
        value := windows.UTF16ToString(mounts[offset:needed])
        if strings.EqualFold(value,mount) { registered = true }
        offset += len(windows.StringToUTF16(value))
    }
    if !registered { return nil,controllerUnavailable("WINDOWS_GLOBAL_MOUNT","Controller Storage Drive Is Not A Globally Registered Volume Mount") }
    root, err := windows.CreateFile(windows.StringToUTF16Ptr(mount),windows.FILE_READ_ATTRIBUTES,windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE|windows.FILE_SHARE_DELETE,nil,windows.OPEN_EXISTING,windows.FILE_FLAG_OPEN_REPARSE_POINT|windows.FILE_FLAG_BACKUP_SEMANTICS,0)
    if err != nil { return nil,err }
    defer windows.CloseHandle(root)
    rootGUID, err := controllerWindowsFinalPath(root,1)
    if err != nil || !strings.EqualFold(rootGUID,guid) { return nil,controllerUnavailable("WINDOWS_SESSION_ALIAS","Controller Storage Drive Has A Session Alias Or Changed Volume Root") }
    rootNT, err := controllerWindowsFinalPath(root,2)
    if err != nil { return nil,err }
    ntPath, err := controllerWindowsFinalPath(handle,2)
    if err != nil { return nil,err }
    suffix := absolute[len(mount):]
    if !strings.EqualFold(guidPath,guid+suffix) || !strings.EqualFold(ntPath,strings.TrimRight(rootNT,`\`)+`\`+suffix) { return nil,controllerUnavailable("WINDOWS_CANONICAL_STORAGE","Controller Storage Path Does Not Match Its Global Volume Identity") }
    filesystem := make([]uint16,261)
    var flags uint32
    if err := windows.GetVolumeInformationByHandle(handle,nil,0,nil,nil,&flags,&filesystem[0],uint32(len(filesystem))); err != nil { return nil,err }
    name := windows.UTF16ToString(filesystem)
    if !strings.EqualFold(name,"NTFS") && !strings.EqualFold(name,"ReFS") || flags&windows.FILE_PERSISTENT_ACLS == 0 || flags&windows.FILE_READ_ONLY_VOLUME != 0 { return nil,controllerUnavailable("WINDOWS_LOCAL_FILESYSTEM","Controller Storage Requires Writable Local NTFS Or ReFS With Persistent ACLs") }
    var identity struct { Volume uint64; File [16]byte }
    if err := windows.GetFileInformationByHandleEx(handle,windows.FileIdInfo,(*byte)(unsafe.Pointer(&identity)),uint32(unsafe.Sizeof(identity))); err != nil { return nil,err }
    return &controllerStorageIdentity{Path:absolute,MountPath:mount,VolumeGUID:guid,VolumeNT:strings.TrimRight(rootNT,`\`)+`\`,VolumeSerial:strconv.FormatUint(identity.Volume,10),FileID:hex.EncodeToString(identity.File[:]),FileSystem:name},nil
}

func controllerStoragePath(role,path string) (*controllerStorageIdentity,error) {
    flags := uint32(windows.FILE_FLAG_OPEN_REPARSE_POINT|windows.FILE_FLAG_BACKUP_SEMANTICS)
    handle, err := windows.CreateFile(windows.StringToUTF16Ptr(path),windows.FILE_READ_ATTRIBUTES,windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE|windows.FILE_SHARE_DELETE,nil,windows.OPEN_EXISTING,flags,0)
    if err != nil { return nil,err }
    defer windows.CloseHandle(handle)
    var information windows.ByHandleFileInformation
    if err := windows.GetFileInformationByHandle(handle,&information); err != nil { return nil,err }
    if information.FileAttributes&windows.FILE_ATTRIBUTE_REPARSE_POINT != 0 { return nil,errors.New("Controller Storage Identity Has A Reparse Point") }
    identity, err := controllerWindowsVolumePath(handle,path)
    if err != nil { return nil,err }
    identity.Role = role
    return identity,nil
}

func verifyControllerStoragePaths(storage []controllerStorageIdentity) error {
    for _, expected := range storage {
        current, err := controllerStoragePath(expected.Role,expected.Path)
        if err != nil { return err }
        if *current != expected { return errors.New("Controller Storage Identity Changed. Preserve Owner Recovery") }
    }
    return nil
}

func controllerSelectionStorage(root,java,release string,layout *controllerAccountLayout) ([]controllerStorageIdentity,error) {
    paths := []struct { role string; path string }{{"install",root},{"runtime",layout.RuntimePath},{"java",java},{"release",release},{"userData",layout.UserDataPath}}
    result := make([]controllerStorageIdentity,0,len(paths))
    for _, path := range paths {
        if err := controllerSecurePath(path.path,path.role != "java"); err != nil { return nil,err }
        identity, err := controllerStoragePath(path.role,path.path)
        if err != nil { return nil,err }
        result = append(result,*identity)
    }
    return result,nil
}
