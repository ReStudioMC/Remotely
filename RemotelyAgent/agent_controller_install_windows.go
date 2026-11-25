package main

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"unsafe"

	"golang.org/x/sys/windows"
)

func controllerTrustedAncestors(path string) error {
	if admitted, err := controllerWindowsLegacyPath(path); err != nil {
		return err
	} else if admitted {
		return nil
	}
	if admitted, err := controllerWindowsEnrolledPath(path); err != nil {
		return err
	} else if admitted {
		return nil
	}
	absolute, err := filepath.Abs(path)
	if err != nil {
		return err
	}
	volume := filepath.VolumeName(absolute)
	if len(volume) != 2 || volume[1] != ':' {
		return errors.New("Controller Requires A Local User Volume")
	}
	current := volume + string(os.PathSeparator)
	if err := controllerInspectWindowsPath(current, true); err != nil {
		return err
	}
	for _, part := range strings.Split(strings.TrimPrefix(absolute[len(volume):], string(os.PathSeparator)), string(os.PathSeparator)) {
		if part == "" {
			continue
		}
		current = filepath.Join(current, part)
		if err := controllerInspectWindowsPath(current, true); err != nil {
			return err
		}
	}
	return nil
}

func controllerSecurePath(path string, directory bool) error {
    if directory {
        if admitted, err := controllerWindowsEnrolledPath(path); err != nil { return err } else if admitted { return nil }
    }
	if directory {
		if admitted, err := controllerWindowsLegacyPath(path); err != nil {
			return err
		} else if admitted {
			return nil
		}
	}
	if err := controllerTrustedAncestors(filepath.Dir(path)); err != nil {
		return err
	}
	return controllerInspectWindowsPath(path, directory)
}

func controllerInspectWindowsPath(path string, directory bool) error {
	return controllerInspectWindowsAccess(path, directory, false)
}

func controllerSecretPath(path string) error {
	if err := controllerTrustedAncestors(filepath.Dir(path)); err != nil {
		return err
	}
	return controllerInspectWindowsAccess(path, false, true)
}

func controllerInspectWindowsAccess(path string, directory, secret bool) error {
	flags := uint32(windows.FILE_FLAG_OPEN_REPARSE_POINT)
	if directory {
		flags |= windows.FILE_FLAG_BACKUP_SEMANTICS
	}
	handle, err := windows.CreateFile(windows.StringToUTF16Ptr(path), windows.READ_CONTROL, windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE|windows.FILE_SHARE_DELETE, nil, windows.OPEN_EXISTING, flags, 0)
	if err != nil {
		return err
	}
	defer windows.CloseHandle(handle)
	var info windows.ByHandleFileInformation
	if err := windows.GetFileInformationByHandle(handle, &info); err != nil {
		return err
	}
	if info.FileAttributes&windows.FILE_ATTRIBUTE_REPARSE_POINT != 0 || (info.FileAttributes&windows.FILE_ATTRIBUTE_DIRECTORY != 0) != directory {
		return errors.New("Controller Storage Has An Unsafe Reparse Point Or Type")
	}
	if _, err := controllerWindowsVolumePath(handle, path); err != nil {
		return err
	}
	descriptor, err := windows.GetSecurityInfo(handle, windows.SE_FILE_OBJECT, windows.OWNER_SECURITY_INFORMATION|windows.DACL_SECURITY_INFORMATION)
	if err != nil {
		return err
	}
	owner, _, err := descriptor.Owner()
	if err != nil {
		return err
	}
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return err
	}
	trusted := func(sid string) bool {
		return sid == user.User.Sid.String() || sid == "S-1-5-18" || sid == "S-1-5-32-544" || sid == "S-1-3-4" || sid == "S-1-5-80-956008885-3418522649-1831038044-1853292631-2271478464"
	}
	if !trusted(owner.String()) {
		return errors.New("Controller Storage Owner Is Untrusted")
	}
	acl, _, err := descriptor.DACL()
	if err != nil {
		return err
	}
	if acl == nil {
		return errors.New("Controller Storage Requires An Explicit DACL")
	}
	getAce := windows.NewLazySystemDLL("advapi32.dll").NewProc("GetAce")
	type aceHeader struct {
		Kind  byte
		Flags byte
		Size  uint16
	}
	type allowedAce struct {
		Header aceHeader
		Mask   uint32
		SID    uint32
	}
	header := (*struct {
		Revision byte
		Padding  byte
		Size     uint16
		Count    uint16
		Padding2 uint16
	})(unsafe.Pointer(acl))
	writes := uint32(0x40000000 | 0x10000000 | 0x00000002 | 0x00000004 | 0x00000010 | 0x00000040 | 0x00000100 | 0x00010000 | 0x00040000 | 0x00080000)
	if directory {
		writes &^= 0x4
	}
	if secret {
		writes = ^uint32(0)
	}
	for index := uint16(0); index < header.Count; index++ {
		var pointer unsafe.Pointer
		ok, _, failure := getAce.Call(uintptr(unsafe.Pointer(acl)), uintptr(index), uintptr(unsafe.Pointer(&pointer)))
		if ok == 0 {
			return failure
		}
		ace := (*allowedAce)(pointer)
		if ace.Header.Flags&0x08 != 0 {
			continue
		}
		if ace.Header.Kind == 1 || ace.Header.Kind == 2 {
			continue
		}
		if ace.Header.Kind != 0 || ace.Header.Size < 12 {
			return errors.New("Controller Storage Has An Unsupported Access Rule")
		}
		sid := (*windows.SID)(unsafe.Pointer(&ace.SID))
		rejected := ace.Mask & writes
		if directory && !secret && owner.String() == "S-1-5-18" && sid.String() == "S-1-5-32-545" && ace.Header.Flags == 2 && ace.Mask == 0x116 {
			programData, err := windows.GetCurrentProcessToken().KnownFolderPath(windows.FOLDERID_ProgramData, windows.KF_FLAG_DEFAULT)
			if err != nil {
				return err
			}
			if strings.EqualFold(path, programData) {
				rejected &^= 0x112
			}
		}
		if rejected != 0 && !trusted(sid.String()) {
			return errors.New("Controller Storage Is Writable By Another Principal")
		}
	}
	return nil
}

func controllerProtectNewPath(path string, directory bool) error {
	if err := secureAgentSecretPath(path, directory); err != nil {
		return err
	}
	return controllerSecurePath(path, directory)
}

func controllerFileLock(path string) (func(), error) {
	return controllerFileLockWait(path, true)
}

func controllerFileLockBusy(err error) bool {
	return errors.Is(err, windows.ERROR_LOCK_VIOLATION)
}

func controllerFileLockWait(path string, wait bool) (func(), error) {
	if err := controllerTrustedAncestors(filepath.Dir(path)); err != nil {
		return nil, err
	}
	return controllerWindowsGateWait(path, true, wait)
}

func syncControllerDirectory(path string) error {
	return controllerSecurePath(path, true)
}

func replaceControllerFile(source, destination string) error {
	return windows.MoveFileEx(windows.StringToUTF16Ptr(source), windows.StringToUTF16Ptr(destination), windows.MOVEFILE_REPLACE_EXISTING|windows.MOVEFILE_WRITE_THROUGH)
}

func moveControllerPayload(source, destination string) error {
	return windows.MoveFileEx(windows.StringToUTF16Ptr(source), windows.StringToUTF16Ptr(destination), windows.MOVEFILE_COPY_ALLOWED|windows.MOVEFILE_WRITE_THROUGH)
}

func controllerPayloadMode(path string, executable, initialize bool) error {
	if initialize {
		return controllerProtectNewPath(path, false)
	}
	return controllerSecurePath(path, false)
}

func controllerPrivateRoot(path string) error {
	if err := controllerTrustedAncestors(filepath.Dir(path)); err != nil {
		return err
	}
	return controllerInspectWindowsAccess(path, true, true)
}
