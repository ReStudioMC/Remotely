package main

import (
	"errors"
	"path/filepath"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

func controllerRegistryAccess(key registry.Key, sid string, private bool) error {
	if _, kind, err := key.GetValue("SymbolicLinkValue", nil); err == nil && kind == registry.LINK || err != nil && !errors.Is(err, registry.ErrNotExist) {
		return errors.New("Controller Account Locator Registry Redirect Requires Recovery")
	}
	descriptor, err := windows.GetSecurityInfo(windows.Handle(key), windows.SE_REGISTRY_KEY, windows.OWNER_SECURITY_INFORMATION|windows.DACL_SECURITY_INFORMATION)
	if err != nil {
		return err
	}
	owner, _, err := descriptor.Owner()
	if err != nil {
		return err
	}
	trusted := func(value string) bool { return value == sid || value == "S-1-5-18" || value == "S-1-5-32-544" }
	if private && owner.String() != sid || !private && !trusted(owner.String()) {
		return errors.New("Controller Account Locator Registry Owner Is Untrusted")
	}
	control, _, err := descriptor.Control()
	if err != nil {
		return err
	}
	if private && control&windows.SE_DACL_PROTECTED == 0 {
		return errors.New("Controller Account Locator Registry DACL Must Be Protected")
	}
	acl, _, err := descriptor.DACL()
	if err != nil {
		return err
	}
	if acl == nil {
		return errors.New("Controller Account Locator Registry Requires An Explicit DACL")
	}
	header := (*struct {
		Revision byte
		Padding  byte
		Size     uint16
		Count    uint16
		Padding2 uint16
	})(unsafe.Pointer(acl))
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
	writes := uint32(registry.SET_VALUE | registry.CREATE_SUB_KEY | registry.CREATE_LINK | windows.DELETE | windows.WRITE_DAC | windows.WRITE_OWNER | windows.GENERIC_WRITE | windows.GENERIC_ALL)
	for index := uint16(0); index < header.Count; index++ {
		var pointer unsafe.Pointer
		ok, _, failure := getAce.Call(uintptr(unsafe.Pointer(acl)), uintptr(index), uintptr(unsafe.Pointer(&pointer)))
		if ok == 0 {
			return failure
		}
		ace := (*allowedAce)(pointer)
		if ace.Header.Flags&0x08 != 0 || ace.Header.Kind == 1 {
			continue
		}
		if ace.Header.Kind != 0 || ace.Header.Size < 12 {
			return errors.New("Controller Account Locator Registry Has An Unsupported Access Rule")
		}
		principal := (*windows.SID)(unsafe.Pointer(&ace.SID))
		if ace.Mask&writes != 0 && !trusted(principal.String()) {
			return errors.New("Controller Account Locator Registry Is Writable By Another Principal")
		}
	}
	return nil
}

func controllerCreateRegistryKey(parent registry.Key, name, sid string) (registry.Key, bool, error) {
	var opened windows.Handle
	open := windows.NewLazySystemDLL("advapi32.dll").NewProc("RegOpenKeyExW")
	status, _, _ := open.Call(uintptr(parent), uintptr(unsafe.Pointer(windows.StringToUTF16Ptr(name))), 8, uintptr(registry.READ|registry.WRITE|registry.WOW64_64KEY), uintptr(unsafe.Pointer(&opened)))
	if status == 0 {
		return registry.Key(opened), false, nil
	}
	if !errors.Is(syscall.Errno(status), registry.ErrNotExist) {
		return 0, false, syscall.Errno(status)
	}
	descriptor, err := windows.SecurityDescriptorFromString("O:" + sid + "D:P(A;;KA;;;" + sid + ")(A;;KA;;;SY)(A;;KA;;;BA)")
	if err != nil {
		return 0, false, err
	}
	attributes := windows.SecurityAttributes{Length: uint32(unsafe.Sizeof(windows.SecurityAttributes{})), SecurityDescriptor: descriptor}
	var handle windows.Handle
	var disposition uint32
	procedure := windows.NewLazySystemDLL("advapi32.dll").NewProc("RegCreateKeyExW")
	status, _, _ = procedure.Call(uintptr(parent), uintptr(unsafe.Pointer(windows.StringToUTF16Ptr(name))), 0, 0, 0, uintptr(registry.READ|registry.WRITE|registry.WOW64_64KEY), uintptr(unsafe.Pointer(&attributes)), uintptr(unsafe.Pointer(&handle)), uintptr(unsafe.Pointer(&disposition)))
	if status != 0 {
		return 0, false, syscall.Errno(status)
	}
	return registry.Key(handle), disposition == 1, nil
}

func controllerFlushRegistryKey(key registry.Key) error {
	procedure := windows.NewLazySystemDLL("advapi32.dll").NewProc("RegFlushKey")
	status, _, _ := procedure.Call(uintptr(key))
	if status != 0 {
		return syscall.Errno(status)
	}
	return nil
}

func controllerAccount() (*controllerAccountIdentity, error) { return controllerWindowsAccount() }

func controllerAccountLock(account *controllerAccountIdentity) (func(), error) {
	return controllerWindowsCompositeGate(account)
}

func controllerCurrentAccountID() string {
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return ""
	}
	return user.User.Sid.String()
}

func controllerAccountData(account *controllerAccountIdentity) (string, error) {
	path, err := windows.GetCurrentProcessToken().KnownFolderPath(windows.FOLDERID_RoamingAppData, windows.KF_FLAG_DEFAULT)
	if err != nil {
		return "", controllerUnavailable("WINDOWS_ACCOUNT_DATA", "The Actual Account Roaming Application Data Folder Must Be Available")
	}
	selected := filepath.Join(path, "ReStudio")
	if !filepath.IsAbs(selected) || filepath.Clean(selected) != selected {
		return "", errors.New("Controller Account Data Path Is Invalid")
	}
	return selected, nil
}

func controllerWindowsLocatorHint(sid string) (string, error) {
	key, err := registry.OpenKey(registry.USERS, sid+`\Software\ReStudio\ControllerAccount`, registry.READ|registry.WOW64_64KEY)
	if errors.Is(err, registry.ErrNotExist) {
		return "", nil
	}
	if err != nil {
		return "", err
	}
	defer key.Close()
	if err := controllerRegistryAccess(key, sid, true); err != nil {
		return "", err
	}
	state, kind, err := key.GetStringValue("State")
	if err != nil || kind != registry.SZ || state != "READY" {
		return "", errors.New("Original Controller Locator Hint Requires Recovery")
	}
	account, kind, err := key.GetStringValue("AccountId")
	if err != nil || kind != registry.SZ || account != sid {
		return "", errors.New("Original Controller Locator Hint Account Changed")
	}
	version, kind, err := key.GetIntegerValue("SchemaVersion")
	if err != nil || kind != registry.DWORD || version != 1 {
		return "", errors.New("Original Controller Locator Hint Schema Changed")
	}
	path, kind, err := key.GetStringValue("LocatorDirectory")
	if err != nil || kind != registry.SZ || !filepath.IsAbs(path) || filepath.Clean(path) != path {
		return "", errors.New("Original Controller Locator Hint Path Changed")
	}
	proof, err := controllerWindowsObject(path, true, false)
	if err != nil {
		return "", err
	}
	defer proof.close()
	descriptor, err := controllerWindowsDescriptor(proof.handle())
	if err != nil {
		return "", err
	}
	owner, _, err := descriptor.Owner()
	if err != nil || owner.String() != sid {
		return "", errors.New("Original Controller Locator Hint Native Owner Changed")
	}
	return path, nil
}
