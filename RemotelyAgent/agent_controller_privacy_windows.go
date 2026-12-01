package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

type controllerAnchorBinding struct {
	Role     string `json:"role"`
	Path     string `json:"path"`
	Identity string `json:"identity"`
}
type controllerAnchorRecord struct {
	scoped           bool
	layout           *controllerAccountLayout
	SchemaVersion    int                       `json:"schemaVersion"`
	AccountID        string                    `json:"accountId"`
	EnrollmentID     string                    `json:"enrollmentId"`
	State            string                    `json:"state"`
	LayoutBase64     string                    `json:"layoutBase64"`
	LayoutSHA256     string                    `json:"layoutSha256"`
	RootBindings     []controllerAnchorBinding `json:"rootBindings"`
	JournalSHA256    string                    `json:"journalSha256"`
	RetirementSHA256 string                    `json:"retirementSha256"`
	Revision         string                    `json:"revision"`
}
type controllerAnchorStage struct {
	SchemaVersion int    `json:"schemaVersion"`
	AccountID     string `json:"accountId"`
	EnrollmentID  string `json:"enrollmentId"`
	Identity      string `json:"identity"`
}
type controllerPrivacyEntry struct {
	Path             string `json:"path"`
	Identity         string `json:"identity"`
	Directory        bool   `json:"directory"`
	Size             string `json:"size"`
	Modified         string `json:"modified"`
	OriginalSecurity string `json:"originalSecurity"`
	IntendedSecurity string `json:"intendedSecurity"`
	Created          bool   `json:"created"`
}
type controllerPrivacyJournal struct {
	SchemaVersion int                      `json:"schemaVersion"`
	AccountID     string                   `json:"accountId"`
	EnrollmentID  string                   `json:"enrollmentId"`
	Entries       []controllerPrivacyEntry `json:"entries"`
}
type controllerWindowsProof struct {
	handles     []windows.Handle
	identity    string
	information windows.ByHandleFileInformation
}

func (proof *controllerWindowsProof) handle() windows.Handle {
	return proof.handles[len(proof.handles)-1]
}
func (proof *controllerWindowsProof) close() {
	for index := len(proof.handles) - 1; index >= 0; index-- {
		windows.CloseHandle(proof.handles[index])
	}
	proof.handles = nil
}

func controllerWindowsObject(path string, directory, write bool) (*controllerWindowsProof, error) {
	return controllerWindowsObjectAccess(path, directory, write, false)
}
func controllerWindowsObjectAccess(path string, directory, write, excludeWrites bool) (*controllerWindowsProof, error) {
	if !filepath.IsAbs(path) || filepath.Clean(path) != path || strings.ContainsAny(path, "\x00\r\n") {
		return nil, errors.New("Controller Native Path Is Invalid")
	}
	volume := filepath.VolumeName(path)
	if len(volume) != 2 || volume[1] != ':' {
		return nil, errors.New("Controller Native Path Requires A Local Drive")
	}
	proof := &controllerWindowsProof{}
	fail := func(err error) (*controllerWindowsProof, error) { proof.close(); return nil, err }
	root := volume + `\`
	paths := []string{root}
	current := root
	for _, part := range strings.Split(strings.TrimPrefix(path[len(volume):], `\`), `\`) {
		if part == "" {
			continue
		}
		current = filepath.Join(current, part)
		paths = append(paths, current)
	}
	if len(paths) > 128 {
		return fail(errors.New("Controller Native Path Exceeds Its Depth Limit"))
	}
	identities := make([]string, 0, len(paths))
	prefix := ""
	for index, named := range paths {
		isDirectory := index < len(paths)-1 || directory
		flags := uint32(windows.FILE_FLAG_OPEN_REPARSE_POINT)
		if isDirectory {
			flags |= windows.FILE_FLAG_BACKUP_SEMANTICS
		}
		access := uint32(windows.READ_CONTROL | windows.FILE_READ_ATTRIBUTES)
		if write && index == len(paths)-1 {
			access |= windows.WRITE_DAC
		}
		share := uint32(windows.FILE_SHARE_READ | windows.FILE_SHARE_WRITE)
		if excludeWrites && index == len(paths)-1 {
			share = windows.FILE_SHARE_READ
		}
		handle, err := windows.CreateFile(windows.StringToUTF16Ptr(named), access, share, nil, windows.OPEN_EXISTING, flags, 0)
		if err != nil {
			return fail(err)
		}
		proof.handles = append(proof.handles, handle)
		var information windows.ByHandleFileInformation
		if err := windows.GetFileInformationByHandle(handle, &information); err != nil {
			return fail(err)
		}
		if information.FileAttributes&windows.FILE_ATTRIBUTE_REPARSE_POINT != 0 || (information.FileAttributes&windows.FILE_ATTRIBUTE_DIRECTORY != 0) != isDirectory || !isDirectory && information.NumberOfLinks != 1 {
			return fail(errors.New("Controller Native Storage Has An Unsafe Link Or Type"))
		}
		storage, err := controllerWindowsVolumePath(handle, named)
		if err != nil {
			return fail(err)
		}
		serial, err := strconv.ParseUint(storage.VolumeSerial, 10, 64)
		if err != nil {
			return fail(err)
		}
		filesystem := "NTFS"
		if strings.EqualFold(storage.FileSystem, "ReFS") {
			filesystem = "REFS"
		}
		observed := strings.ToLower(storage.VolumeGUID) + "|" + strings.ToLower(storage.VolumeNT) + "|" + filesystem + "|"
		if prefix != "" && prefix != observed {
			return fail(errors.New("Controller Native Storage Volume Changed Across Its Lineage"))
		}
		prefix = observed
		identities = append(identities, strconv.FormatUint(serial, 16)+":"+strings.ToLower(storage.FileID))
		if index == len(paths)-1 {
			proof.information = information
		}
	}
	proof.identity = prefix + strings.Join(identities, "/")
	return proof, nil
}
func controllerWindowsDescriptor(handle windows.Handle) (*windows.SECURITY_DESCRIPTOR, error) {
	return windows.GetSecurityInfo(handle, windows.SE_FILE_OBJECT, windows.OWNER_SECURITY_INFORMATION|windows.GROUP_SECURITY_INFORMATION|windows.DACL_SECURITY_INFORMATION)
}
func controllerWindowsSecurity(descriptor *windows.SECURITY_DESCRIPTOR) (string, error) {
	control, _, err := descriptor.Control()
	if err != nil {
		return "", err
	}
	if control&windows.SE_SELF_RELATIVE == 0 {
		descriptor, err = descriptor.ToSelfRelative()
		if err != nil {
			return "", err
		}
	}
	length := descriptor.Length()
	if length < 20 || length > 65536 {
		return "", errors.New("Controller Security Descriptor Size Is Invalid")
	}
	raw := append([]byte(nil), unsafe.Slice((*byte)(unsafe.Pointer(descriptor)), int(length))...)
	return base64.StdEncoding.EncodeToString(raw), nil
}
func controllerWindowsDecodeSecurity(value string) (*windows.SECURITY_DESCRIPTOR, []byte, error) {
	raw, err := base64.StdEncoding.DecodeString(value)
	if err != nil || len(raw) < 20 || len(raw) > 65536 {
		return nil, nil, errors.New("Controller Security Journal Descriptor Is Invalid")
	}
	descriptor := (*windows.SECURITY_DESCRIPTOR)(unsafe.Pointer(&raw[0]))
	if !descriptor.IsValid() || int(descriptor.Length()) != len(raw) {
		return nil, nil, errors.New("Controller Security Journal Descriptor Is Invalid")
	}
	control, _, err := descriptor.Control()
	if err != nil || control&windows.SE_SELF_RELATIVE == 0 {
		return nil, nil, errors.New("Controller Security Journal Must Be Self Relative")
	}
	return descriptor, raw, nil
}
func controllerWindowsIntended(original *windows.SECURITY_DESCRIPTOR, sid string, directory bool) (string, error) {
	absolute, err := original.ToAbsolute()
	if err != nil {
		return "", err
	}
	flags := ""
	if directory {
		flags = "OICI"
	}
	private, err := windows.SecurityDescriptorFromString("D:P(A;" + flags + ";FA;;;" + sid + ")(A;" + flags + ";FA;;;SY)(A;" + flags + ";FA;;;BA)")
	if err != nil {
		return "", err
	}
	dacl, _, err := private.DACL()
	if err != nil {
		return "", err
	}
	if err := absolute.SetDACL(dacl, true, false); err != nil {
		return "", err
	}
	if err := absolute.SetControl(windows.SE_DACL_PROTECTED|windows.SE_DACL_AUTO_INHERIT_REQ|windows.SE_DACL_AUTO_INHERITED, windows.SE_DACL_PROTECTED); err != nil {
		return "", err
	}
	relative, err := absolute.ToSelfRelative()
	if err != nil {
		return "", err
	}
	return controllerWindowsSecurity(relative)
}
func controllerWindowsSameSecurity(left, right *windows.SECURITY_DESCRIPTOR) bool {
	leftOwner, _, err := left.Owner()
	if err != nil {
		return false
	}
	rightOwner, _, err := right.Owner()
	if err != nil || leftOwner.String() != rightOwner.String() {
		return false
	}
	leftGroup, _, err := left.Group()
	if err != nil {
		return false
	}
	rightGroup, _, err := right.Group()
	if err != nil || leftGroup.String() != rightGroup.String() {
		return false
	}
	lc, _, err := left.Control()
	if err != nil {
		return false
	}
	rc, _, err := right.Control()
	if err != nil || lc&(windows.SE_DACL_PRESENT|windows.SE_DACL_PROTECTED) != rc&(windows.SE_DACL_PRESENT|windows.SE_DACL_PROTECTED) {
		return false
	}
	la, _, err := left.DACL()
	if err != nil || la == nil {
		return false
	}
	ra, _, err := right.DACL()
	if err != nil || ra == nil {
		return false
	}
	type header struct {
		Revision byte
		Padding  byte
		Size     uint16
		Count    uint16
		Padding2 uint16
	}
	lh := (*header)(unsafe.Pointer(la))
	rh := (*header)(unsafe.Pointer(ra))
	if lh.Count != rh.Count {
		return false
	}
	get := windows.NewLazySystemDLL("advapi32.dll").NewProc("GetAce")
	for index := uint16(0); index < lh.Count; index++ {
		var lp, rp unsafe.Pointer
		ok, _, _ := get.Call(uintptr(unsafe.Pointer(la)), uintptr(index), uintptr(unsafe.Pointer(&lp)))
		if ok == 0 {
			return false
		}
		ok, _, _ = get.Call(uintptr(unsafe.Pointer(ra)), uintptr(index), uintptr(unsafe.Pointer(&rp)))
		if ok == 0 {
			return false
		}
		type aceHeader struct {
			Kind  byte
			Flags byte
			Size  uint16
		}
		a := (*aceHeader)(lp)
		b := (*aceHeader)(rp)
		if a.Kind != b.Kind || a.Flags != b.Flags || a.Size < 4 || b.Size < 4 || a.Size != b.Size || !bytes.Equal(unsafe.Slice((*byte)(lp), int(a.Size)), unsafe.Slice((*byte)(rp), int(b.Size))) {
			return false
		}
	}
	return true
}
func controllerWindowsPrivateHandle(handle windows.Handle, sid string, directory bool) error {
	return controllerWindowsPrivateAccess(handle, sid, directory, true)
}
func controllerWindowsPrivateAccess(handle windows.Handle, sid string, directory, protected bool) error {
	return controllerWindowsStorageAccess(handle, sid, directory, protected, false)
}
func controllerWindowsStorageAccess(handle windows.Handle, sid string, directory, protected, coordination bool) error {
	descriptor, err := controllerWindowsDescriptor(handle)
	if err != nil {
		return err
	}
	owner, _, err := descriptor.Owner()
	if err != nil || owner.String() != sid && ((!directory && !coordination) || owner.String() != "S-1-5-18" && owner.String() != "S-1-5-32-544") {
		return errors.New("Controller Private Storage Owner Is Untrusted")
	}
	control, _, err := descriptor.Control()
	if err != nil || protected && control&windows.SE_DACL_PROTECTED == 0 {
		return errors.New("Controller Private Storage Requires A Protected DACL")
	}
	acl, _, err := descriptor.DACL()
	if err != nil || acl == nil {
		return errors.New("Controller Private Storage Requires An Explicit DACL")
	}
	type aclHeader struct {
		Revision byte
		Padding  byte
		Size     uint16
		Count    uint16
		Padding2 uint16
	}
	count := (*aclHeader)(unsafe.Pointer(acl)).Count
	if count == 0 {
		return errors.New("Controller Private Storage Has No Access Rules")
	}
	get := windows.NewLazySystemDLL("advapi32.dll").NewProc("GetAce")
	for index := uint16(0); index < count; index++ {
		var pointer unsafe.Pointer
		ok, _, _ := get.Call(uintptr(unsafe.Pointer(acl)), uintptr(index), uintptr(unsafe.Pointer(&pointer)))
		if ok == 0 {
			return errors.New("Controller Private Storage Access Rule Is Unavailable")
		}
		type allowedAce struct {
			Kind  byte
			Flags byte
			Size  uint16
			Mask  uint32
			SID   uint32
		}
		ace := (*allowedAce)(pointer)
		if ace.Kind != 0 || ace.Size < 12 {
			return errors.New("Controller Private Storage Access Rule Is Unsupported")
		}
		principal := (*windows.SID)(unsafe.Pointer(&ace.SID))
		if !principal.IsValid() || principal.String() != sid && principal.String() != "S-1-5-18" && principal.String() != "S-1-5-32-544" {
			return errors.New("Controller Private Storage Allows Another Principal")
		}
	}
	return nil
}
func controllerWindowsCreateDirectory(path, sid string) (bool, error) {
	descriptor, err := windows.SecurityDescriptorFromString("O:" + sid + "D:P(A;OICI;FA;;;" + sid + ")(A;OICI;FA;;;SY)(A;OICI;FA;;;BA)")
	if err != nil {
		return false, err
	}
	attributes := &windows.SecurityAttributes{Length: uint32(unsafe.Sizeof(windows.SecurityAttributes{})), SecurityDescriptor: descriptor}
	err = windows.CreateDirectory(windows.StringToUTF16Ptr(path), attributes)
	if errors.Is(err, windows.ERROR_ALREADY_EXISTS) {
		return false, nil
	}
	return err == nil, err
}
func controllerWindowsAnchorPath(sid string) (string, error) {
	parent, err := windows.GetCurrentProcessToken().KnownFolderPath(windows.FOLDERID_ProgramData, windows.KF_FLAG_DEFAULT)
	if err != nil {
		return "", controllerUnavailable("WINDOWS_PROGRAM_DATA", "The Native ProgramData Folder Is Unavailable")
	}
	if !filepath.IsAbs(parent) || filepath.Clean(parent) != parent {
		return "", errors.New("Controller Native ProgramData Path Is Invalid")
	}
	if err := controllerTrustedAncestors(parent); err != nil {
		return "", err
	}
	return filepath.Join(parent, "ReStudio-Controller-"+sid), nil
}
func controllerWindowsWrite(path string, value any, replace bool) error {
	raw, err := json.Marshal(value)
	if err != nil {
		return err
	}
	return controllerWindowsWriteBytes(path, raw, replace)
}
func controllerWindowsWriteBytes(path string, raw []byte, replace bool) error {
	parent, err := controllerWindowsObject(filepath.Dir(path), true, false)
	if err != nil {
		return err
	}
	defer parent.close()
	if err := controllerWindowsPrivateHandle(parent.handle(), controllerCurrentAccountID(), true); err != nil {
		return err
	}
	id, err := controllerUUID()
	if err != nil {
		return err
	}
	temporary := filepath.Join(filepath.Dir(path), ".enrollment-"+filepath.Base(path)+"-"+id+".tmp")
	file, err := controllerCreateFile(temporary, 0600)
	if err != nil {
		return err
	}
	defer os.Remove(temporary)
	if _, err := file.Write(raw); err != nil {
		file.Close()
		return err
	}
	if err := file.Sync(); err != nil {
		file.Close()
		return err
	}
	if err := file.Close(); err != nil {
		return err
	}
	flags := uint32(windows.MOVEFILE_WRITE_THROUGH)
	if replace {
		flags |= windows.MOVEFILE_REPLACE_EXISTING
	}
	return windows.MoveFileEx(windows.StringToUTF16Ptr(temporary), windows.StringToUTF16Ptr(path), flags)
}
func controllerWindowsRead(path string, limit int) ([]byte, error) {
	proof, err := controllerWindowsObject(path, false, false)
	if err != nil {
		return nil, err
	}
	defer proof.close()
	if err := controllerWindowsPrivateHandle(proof.handle(), controllerCurrentAccountID(), false); err != nil {
		return nil, err
	}
	return readControllerBytes(path, int64(limit))
}
func controllerWindowsStage(account *controllerAccountIdentity) (*controllerAnchorStage, error) {
	created, err := controllerWindowsCreateDirectory(account.AnchorDirectory, account.ID)
	if err != nil {
		return nil, err
	}
	proof, err := controllerWindowsObject(account.AnchorDirectory, true, false)
	if err != nil {
		return nil, err
	}
	defer proof.close()
	if err := controllerWindowsAnchorOwner(proof.handle(), account.ID); err != nil {
		return nil, err
	}
	if err := controllerWindowsPrivateHandle(proof.handle(), account.ID, true); err != nil {
		return nil, err
	}
	path := filepath.Join(account.AnchorDirectory, "staging.json")
	if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
		if _, err := os.Lstat(filepath.Join(account.AnchorDirectory, "anchor.json")); err == nil {
			return nil, errors.New("Established Controller Staging Provenance Is Missing. Preserve Recovery")
		} else if !errors.Is(err, os.ErrNotExist) {
			return nil, err
		}
		gate, err := controllerWindowsGate(filepath.Join(account.AnchorDirectory, "account.gate"), true)
		if err != nil {
			return nil, err
		}
		defer gate()
		if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
			if err := controllerWindowsRecoverStage(account, proof.identity); err != nil {
				return nil, err
			}
		} else if err != nil {
			return nil, err
		}
	} else if err != nil {
		return nil, err
	}
	if _, err := os.Lstat(path); err == nil {
		raw, err := controllerWindowsRead(path, 65536)
		if err != nil {
			return nil, err
		}
		var stage controllerAnchorStage
		if err := decodeControllerRecord(raw, &stage, []string{"schemaVersion", "accountId", "enrollmentId", "identity"}); err != nil {
			return nil, err
		}
		if stage.SchemaVersion != 1 || stage.AccountID != account.ID || !controllerActivationPattern.MatchString(stage.EnrollmentID) || stage.Identity != proof.identity {
			return nil, errors.New("Controller Staging Anchor Identity Changed")
		}
		return &stage, nil
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	entries, err := os.ReadDir(account.AnchorDirectory)
	if err != nil {
		return nil, err
	}
	if !created {
		for _, entry := range entries {
			if _, err := controllerWindowsKnownStageEntry(account, entry); err != nil {
				return nil, err
			}
		}
	}
	id, err := controllerUUID()
	if err != nil {
		return nil, err
	}
	stage := &controllerAnchorStage{1, account.ID, id, proof.identity}
	if err := controllerWindowsWrite(path, stage, false); err != nil {
		return nil, err
	}
	return stage, nil
}

type controllerWindowsAnchorAdmission struct {
	stamp  string
	record controllerAnchorRecord
}

var controllerWindowsAnchorResident = struct {
	sync.Mutex
	values map[string]controllerWindowsAnchorAdmission
}{values: map[string]controllerWindowsAnchorAdmission{}}

func controllerWindowsAnchorClone(record controllerAnchorRecord) *controllerAnchorRecord {
	record.RootBindings = append([]controllerAnchorBinding(nil), record.RootBindings...)
	if record.layout != nil {
		copy := *record.layout
		record.layout = &copy
	}
	return &record
}
func controllerWindowsAnchorStamp(path string) (string, error) {
	proof, err := controllerWindowsObject(path, false, false)
	if err != nil {
		return "", err
	}
	defer proof.close()
	if err := controllerWindowsPrivateHandle(proof.handle(), controllerCurrentAccountID(), false); err != nil {
		return "", err
	}
	var basic struct {
		Creation, Access, Write, Change int64
		Attributes                      uint32
		Padding                         uint32
	}
	if err := windows.GetFileInformationByHandleEx(proof.handle(), windows.FileBasicInfo, (*byte)(unsafe.Pointer(&basic)), uint32(unsafe.Sizeof(basic))); err != nil {
		return "", err
	}
	info := proof.information
	return proof.identity + "|" + strconv.FormatUint(uint64(info.FileSizeHigh)<<32|uint64(info.FileSizeLow), 10) + "|" + strconv.FormatInt(basic.Write, 10) + "|" + strconv.FormatInt(basic.Change, 10), nil
}
func controllerWindowsReadAnchor(account *controllerAccountIdentity) (*controllerAnchorRecord, error) {
	path := filepath.Join(account.AnchorDirectory, "anchor.json")
	if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
		return nil, nil
	} else if err != nil {
		return nil, err
	}
	stamp, err := controllerWindowsAnchorStamp(path)
	if err != nil {
		return nil, err
	}
	controllerWindowsAnchorResident.Lock()
	prior, exists := controllerWindowsAnchorResident.values[path]
	controllerWindowsAnchorResident.Unlock()
	if exists && prior.stamp == stamp && prior.record.State == "READY" {
		admitted := controllerWindowsAnchorClone(prior.record)
		if err := controllerWindowsVerifyBindings(account, admitted); err != nil {
			return nil, err
		}
		return admitted, nil
	}
	raw, err := controllerWindowsRead(path, 65536)
	if err != nil {
		return nil, err
	}
	after, err := controllerWindowsAnchorStamp(path)
	if err != nil || after != stamp {
		return nil, errors.New("Controller Anchor Changed During Admission")
	}
	var record controllerAnchorRecord
	if err := decodeControllerRecord(raw, &record, []string{"schemaVersion", "accountId", "enrollmentId", "state", "layoutBase64", "layoutSha256", "rootBindings", "journalSha256", "retirementSha256", "revision"}); err != nil {
		return nil, err
	}
	revision, err := strconv.ParseUint(record.Revision, 10, 64)
	if err != nil || revision == 0 || strconv.FormatUint(revision, 10) != record.Revision || (record.SchemaVersion != 1 && record.SchemaVersion != 2) || record.AccountID != account.ID || !controllerActivationPattern.MatchString(record.EnrollmentID) || record.State != "READY" && record.State != "ENROLLING" || !controllerDigest(record.JournalSHA256) {
		return nil, errors.New("Controller Anchor Admission Is Invalid")
	}
	if (record.LayoutBase64 == "") != (record.LayoutSHA256 == "") || record.LayoutSHA256 != "" && !controllerDigest(record.LayoutSHA256) || record.RetirementSHA256 != "" && !controllerDigest(record.RetirementSHA256) || len(record.RootBindings) != 4 {
		return nil, errors.New("Controller Anchor Bindings Are Invalid")
	}
	if err := controllerWindowsVerifyBindings(account, &record); err != nil {
		return nil, err
	}
	if record.LayoutBase64 != "" {
		layout, err := base64.StdEncoding.DecodeString(record.LayoutBase64)
		if err != nil || len(layout) > 65536 || controllerBytesDigest(layout) != record.LayoutSHA256 {
			return nil, errors.New("Controller Anchored Layout Bytes Changed")
		}
		scope, scopeErr := parseScopedExecutionEnrollment(layout, account.ID)
		if scopeErr == nil {
			record.scoped = true
			expected := layout
			if len(scope.original) != 0 {
				expected = scope.original
			}
			for _, binding := range record.RootBindings {
				if binding.Role != "locator" {
					continue
				}
				committed, err := controllerWindowsRead(filepath.Join(binding.Path, "layout.json"), 65536)
				if err != nil || !bytes.Equal(committed, expected) {
					return nil, errors.New("Original Scoped Controller Enrollment Changed")
				}
			}
			if len(scope.original) != 0 {
				layout = scope.original
			}
		}
		if !record.scoped || len(scope.original) != 0 {
			var selected controllerAccountLayout
			if err := decodeControllerRecord(layout, &selected, []string{"schemaVersion", "accountId", "layoutId", "runtimePath", "userDataPath", "installPath"}); err != nil {
				return nil, err
			}
			if selected.SchemaVersion != 1 || selected.AccountID != account.ID || !controllerActivationPattern.MatchString(selected.LayoutID) {
				return nil, errors.New("Controller Anchored Layout Account Changed")
			}
			for _, path := range []string{selected.InstallPath, selected.RuntimePath, selected.UserDataPath} {
				if !filepath.IsAbs(path) || filepath.Clean(path) != path || strings.ContainsAny(path, "\x00\r\n") {
					return nil, errors.New("Controller Anchored Layout Path Is Invalid")
				}
			}
			if selected.InstallPath == selected.RuntimePath || selected.InstallPath == selected.UserDataPath || selected.RuntimePath == selected.UserDataPath {
				return nil, errors.New("Controller Anchored Layout Roles Conflict")
			}
			if !record.scoped {
				record.layout = &selected
			}
			expected := map[string]string{"anchor": account.AnchorDirectory, "locator": filepath.Dir(selected.InstallPath), "runtime": selected.RuntimePath, "userData": selected.UserDataPath}
			for _, binding := range record.RootBindings {
				if binding.Path != expected[binding.Role] {
					return nil, errors.New("Controller Anchor Layout Root Bindings Changed")
				}
			}
		}
	}
	journal, err := controllerWindowsRead(filepath.Join(account.AnchorDirectory, "journal-"+record.EnrollmentID+".json"), 64*1024*1024)
	if err != nil || controllerBytesDigest(journal) != record.JournalSHA256 {
		return nil, errors.New("Controller Enrollment Journal Changed")
	}
	if exists {
		oldRevision, err := strconv.ParseUint(prior.record.Revision, 10, 64)
		if err != nil || revision < oldRevision || revision == oldRevision && stamp != prior.stamp {
			return nil, errors.New("Controller Anchor Revision Changed Without A Committed Advance")
		}
	}
	controllerWindowsAnchorResident.Lock()
	controllerWindowsAnchorResident.values[path] = controllerWindowsAnchorAdmission{stamp, record}
	controllerWindowsAnchorResident.Unlock()
	return controllerWindowsAnchorClone(record), nil
}
func controllerWindowsVerifyBindings(account *controllerAccountIdentity, record *controllerAnchorRecord) error {
	roles := map[string]bool{}
	if len(record.RootBindings) != 4 {
		return errors.New("Controller Anchor Root Roles Changed")
	}
	for _, binding := range record.RootBindings {
		if roles[binding.Role] || binding.Role != "anchor" && binding.Role != "locator" && binding.Role != "runtime" && binding.Role != "userData" {
			return errors.New("Controller Anchor Roles Are Invalid")
		}
		roles[binding.Role] = true
		if binding.Role == "anchor" && binding.Path != account.AnchorDirectory {
			return errors.New("Controller Anchor Self Binding Changed")
		}
		proof, err := controllerWindowsObject(binding.Path, true, false)
		if err != nil {
			return err
		}
		same := proof.identity == binding.Identity
		if same && binding.Role == "anchor" {
			err = controllerWindowsAnchorOwner(proof.handle(), account.ID)
			if err != nil {
				proof.close()
				return err
			}
		}
		if same && (record.State == "READY" || binding.Role == "anchor") && (record.SchemaVersion == 1 || binding.Role != "userData") {
			err = controllerWindowsPrivateHandle(proof.handle(), account.ID, true)
		}
		proof.close()
		if err != nil {
			return err
		}
		if !same {
			return errors.New("Controller Anchor Native Root Identity Changed")
		}
	}
	return nil
}
func controllerWindowsAccount() (*controllerAccountIdentity, error) {
	var impersonation windows.Token
	if err := windows.OpenThreadToken(windows.CurrentThread(), windows.TOKEN_QUERY, true, &impersonation); err == nil {
		impersonation.Close()
		return nil, errors.New("Controller Requires The Actual Unimpersonated Process Account")
	} else if err != windows.ERROR_NO_TOKEN {
		return nil, err
	}
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return nil, err
	}
	home, err := windows.GetCurrentProcessToken().GetUserProfileDirectory()
	if err != nil {
		return nil, err
	}
	anchor, err := controllerWindowsAnchorPath(user.User.Sid.String())
	if err != nil {
		return nil, err
	}
	account := &controllerAccountIdentity{ID: user.User.Sid.String(), Home: home, LocatorDirectory: filepath.Join(home, ".restudio", "controller-owner"), AnchorDirectory: anchor}
	record, err := controllerWindowsReadAnchor(account)
	if err != nil {
		return nil, err
	}
	if record == nil || record.State == "ENROLLING" {
		if _, err := controllerWindowsStage(account); err != nil {
			return nil, err
		}
	}
	if record == nil {
		hint, err := controllerWindowsLocatorHint(account.ID)
		if err != nil {
			return nil, err
		}
		if hint != "" {
			account.LocatorDirectory = hint
		}
	}
	if record != nil {
		for _, binding := range record.RootBindings {
			if binding.Role == "locator" {
				account.LocatorDirectory = binding.Path
			}
		}
	}
	if record != nil && record.LayoutBase64 != "" && !record.scoped {
		if record.layout == nil {
			return nil, errors.New("Controller Anchored Layout Admission Is Missing")
		}
		account.LocatorDirectory = filepath.Dir(record.layout.InstallPath)
	}
	return account, nil
}
func controllerWindowsGate(path string, create bool) (func(), error) {
	return controllerWindowsGateWait(path, create, true)
}
func controllerWindowsGateWait(path string, create, wait bool) (func(), error) {
	disposition := uint32(windows.OPEN_EXISTING)
	var attributes *windows.SecurityAttributes
	if create {
		disposition = windows.OPEN_ALWAYS
		descriptor, err := windows.SecurityDescriptorFromString("O:" + controllerCurrentAccountID() + "D:P(A;;FA;;;" + controllerCurrentAccountID() + ")(A;;FA;;;SY)(A;;FA;;;BA)")
		if err != nil {
			return nil, err
		}
		attributes = &windows.SecurityAttributes{Length: uint32(unsafe.Sizeof(windows.SecurityAttributes{})), SecurityDescriptor: descriptor}
	}
	handle, err := windows.CreateFile(windows.StringToUTF16Ptr(path), windows.GENERIC_READ|windows.GENERIC_WRITE|windows.READ_CONTROL, windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE, attributes, disposition, windows.FILE_FLAG_OPEN_REPARSE_POINT, 0)
	if err != nil {
		return nil, err
	}
	fail := func(err error) (func(), error) { windows.CloseHandle(handle); return nil, err }
	var information windows.ByHandleFileInformation
	if err := windows.GetFileInformationByHandle(handle, &information); err != nil {
		return fail(err)
	}
	if information.FileAttributes&(windows.FILE_ATTRIBUTE_REPARSE_POINT|windows.FILE_ATTRIBUTE_DIRECTORY) != 0 || information.NumberOfLinks != 1 {
		return fail(errors.New("Controller Gate Is Not An Original File"))
	}
	descriptor, err := controllerWindowsDescriptor(handle)
	if err != nil {
		return fail(err)
	}
	owner, _, err := descriptor.Owner()
	if err != nil || owner.String() != controllerCurrentAccountID() {
		return fail(errors.New("Controller Gate Owner Changed"))
	}
	var overlap windows.Overlapped
	deadline := time.Now().Add(30 * time.Second)
	for {
		err = windows.LockFileEx(handle, windows.LOCKFILE_EXCLUSIVE_LOCK|windows.LOCKFILE_FAIL_IMMEDIATELY, 0, 1, 0, &overlap)
		if err == nil {
			break
		}
		if !wait {
			return fail(err)
		}
		if !errors.Is(err, windows.ERROR_LOCK_VIOLATION) || time.Now().After(deadline) {
			return fail(errors.New("Controller Original Owner Is Still Active"))
		}
		time.Sleep(20 * time.Millisecond)
	}
	return func() { windows.UnlockFileEx(handle, 0, 1, 0, &overlap); windows.CloseHandle(handle) }, nil
}
func controllerWindowsCompositeGate(account *controllerAccountIdentity) (func(), error) {
	record, err := controllerWindowsReadAnchor(account)
	if err != nil {
		return nil, err
	}
	anchorGate := filepath.Join(account.AnchorDirectory, "account.gate")
	if record != nil {
		if _, err := os.Lstat(anchorGate); err != nil {
			return nil, errors.New("Established Controller Anchor Gate Is Missing. Preserve Recovery")
		}
	}
	first, err := controllerWindowsGate(anchorGate, record == nil)
	if err != nil {
		return nil, err
	}
	path := filepath.Join(account.LocatorDirectory, "account.gate")
	if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
		if record != nil {
			first()
			return nil, errors.New("Established Original Controller Gate Is Missing. Preserve Recovery")
		}
		if _, err := os.Lstat(filepath.Join(account.LocatorDirectory, "layout.json")); err == nil {
			first()
			return nil, errors.New("Original Controller Layout Has No Original Gate. Preserve Recovery")
		} else if !errors.Is(err, os.ErrNotExist) {
			first()
			return nil, err
		}
	} else if err != nil {
		first()
		return nil, err
	}
	if err := controllerWindowsMakePath(account.LocatorDirectory, nil); err != nil {
		first()
		return nil, err
	}
	second, err := controllerWindowsGate(path, record == nil)
	if err != nil {
		first()
		return nil, err
	}
	proof, err := controllerWindowsObject(path, false, false)
	if err != nil {
		second()
		first()
		return nil, err
	}
	err = controllerWindowsPrivateHandle(proof.handle(), account.ID, false)
	proof.close()
	if err != nil {
		second()
		first()
		return nil, err
	}
	return func() { second(); first() }, nil
}
func controllerWindowsRoots(account *controllerAccountIdentity) (*controllerAccountLayout, []byte, error) {
	path := filepath.Join(account.LocatorDirectory, "layout.json")
	if _, err := os.Lstat(path); err == nil {
		proof, err := controllerWindowsObject(path, false, false)
		if err != nil {
			return nil, nil, err
		}
		defer proof.close()
		descriptor, err := controllerWindowsDescriptor(proof.handle())
		if err != nil {
			return nil, nil, err
		}
		owner, _, err := descriptor.Owner()
		if err != nil || owner.String() != account.ID {
			return nil, nil, errors.New("Original Controller Layout Owner Changed")
		}
		if err := controllerInspectWindowsAccess(path, false, false); err != nil {
			return nil, nil, err
		}
		raw, err := readControllerBytes(path, 65536)
		if err != nil {
			return nil, nil, err
		}
		var layout controllerAccountLayout
		if err := decodeControllerRecord(raw, &layout, []string{"schemaVersion", "accountId", "layoutId", "runtimePath", "userDataPath", "installPath"}); err != nil {
			return nil, nil, err
		}
		if layout.SchemaVersion != 1 || layout.AccountID != account.ID || !controllerActivationPattern.MatchString(layout.LayoutID) || layout.InstallPath != filepath.Join(account.LocatorDirectory, "installation") {
			return nil, nil, errors.New("Original Controller Layout Identity Changed")
		}
		return &layout, raw, nil
	} else if !errors.Is(err, os.ErrNotExist) {
		return nil, nil, err
	}
	data, err := controllerAccountData(account)
	if err != nil {
		return nil, nil, err
	}
	return &controllerAccountLayout{SchemaVersion: 1, AccountID: account.ID, RuntimePath: filepath.Join(data, "shared", "runtime", "managed-process-controller"), UserDataPath: data, InstallPath: filepath.Join(account.LocatorDirectory, "installation")}, nil, nil
}
func controllerWindowsReady(account *controllerAccountIdentity) error {
	record, err := controllerWindowsReadAnchor(account)
	if err != nil {
		return err
	}
	if record == nil || record.State != "READY" {
		return controllerUnavailable("WINDOWS_ACCOUNT_ENROLLMENT", "Retire The Original Controller And Retry Private Storage Enrollment")
	}
	return nil
}
func controllerWindowsEnrolledPath(path string) (bool, error) {
	sid := controllerCurrentAccountID()
	anchor, err := controllerWindowsAnchorPathUnchecked(sid)
	if err != nil {
		return false, err
	}
	if path == anchor || strings.HasPrefix(strings.ToLower(path), strings.ToLower(anchor)+`\`) {
		return false, nil
	}
	account := &controllerAccountIdentity{ID: sid, AnchorDirectory: anchor}
	record, err := controllerWindowsReadAnchor(account)
	if err != nil {
		return false, err
	}
	if record == nil {
		return false, nil
	}
	for _, binding := range record.RootBindings {
		if strings.EqualFold(path, binding.Path) || strings.HasPrefix(strings.ToLower(path), strings.ToLower(binding.Path)+`\`) {
			if record.State != "READY" {
				return false, errors.New("Controller Private Storage Enrollment Is Pending")
			}
			proof, err := controllerWindowsObject(path, true, false)
			if err != nil {
				return false, err
			}
			defer proof.close()
			if proof.identity != binding.Identity && !strings.HasPrefix(proof.identity, binding.Identity+"/") {
				return false, errors.New("Controller Enrolled Native Lineage Changed")
			}
			components := strings.Count(binding.Identity, "/") + 1
			for index := components - 1; index < len(proof.handles); index++ {
				if record.SchemaVersion == 2 && binding.Role == "userData" && strings.EqualFold(path, binding.Path) {
					continue
				}
				if err := controllerWindowsPrivateAccess(proof.handles[index], sid, true, index == components-1); err != nil {
					return false, err
				}
			}
			return true, nil
		}
	}
	return false, nil
}
func controllerWindowsAnchorPathUnchecked(sid string) (string, error) {
	parent, err := windows.GetCurrentProcessToken().KnownFolderPath(windows.FOLDERID_ProgramData, windows.KF_FLAG_DEFAULT)
	if err != nil {
		return "", err
	}
	return filepath.Join(parent, "ReStudio-Controller-"+sid), nil
}

func controllerWindowsSetSecurity(handle windows.Handle, value string) error {
	descriptor, raw, err := controllerWindowsDecodeSecurity(value)
	if err != nil {
		return err
	}
	control, _, err := descriptor.Control()
	if err != nil || control&windows.SE_DACL_PROTECTED == 0 {
		return errors.New("Controller Intended DACL Must Be Protected")
	}
	status, _, _ := windows.NewLazySystemDLL("ntdll.dll").NewProc("NtSetSecurityObject").Call(uintptr(handle), uintptr(windows.DACL_SECURITY_INFORMATION), uintptr(unsafe.Pointer(descriptor)))
	if status != 0 {
		return fmt.Errorf("Controller Native Security Transition Failed With NTSTATUS 0x%08x", uint32(status))
	}
	current, err := controllerWindowsDescriptor(handle)
	if err != nil {
		return err
	}
	if !controllerWindowsSameSecurity(current, descriptor) {
		return errors.New("Controller Security Transition Requires Recovery")
	}
	runtime.KeepAlive(raw)
	return nil
}
func controllerWindowsProtectFile(path string) error {
	proof, err := controllerWindowsObject(path, false, true)
	if err != nil {
		return err
	}
	defer proof.close()
	descriptor, err := controllerWindowsDescriptor(proof.handle())
	if err != nil {
		return err
	}
	owner, _, err := descriptor.Owner()
	if err != nil || owner.String() != controllerCurrentAccountID() {
		return errors.New("Controller New Metadata Owner Changed")
	}
	intended, err := controllerWindowsIntended(descriptor, controllerCurrentAccountID(), false)
	if err != nil {
		return err
	}
	return controllerWindowsSetSecurity(proof.handle(), intended)
}
func controllerWindowsMakePath(path string, created map[string]bool) error {
	missing := []string{}
	selected := path
	for {
		proof, err := controllerWindowsObject(selected, true, false)
		if err == nil {
			proof.close()
			break
		}
		if !errors.Is(err, windows.ERROR_FILE_NOT_FOUND) && !errors.Is(err, windows.ERROR_PATH_NOT_FOUND) && !errors.Is(err, os.ErrNotExist) {
			return err
		}
		if len(missing) >= 128 || filepath.Dir(selected) == selected {
			return errors.New("Controller Directory Creation Exceeds Its Bound")
		}
		missing = append(missing, selected)
		selected = filepath.Dir(selected)
	}
	for index := len(missing) - 1; index >= 0; index-- {
		parent, err := controllerWindowsObject(filepath.Dir(missing[index]), true, false)
		if err != nil {
			return err
		}
		made, err := controllerWindowsCreateDirectory(missing[index], controllerCurrentAccountID())
		parent.close()
		if err != nil {
			return err
		}
		if !made {
			return errors.New("Controller Directory Appeared During Private Creation")
		}
		if created != nil {
			created[missing[index]] = true
		}
	}
	return nil
}
func controllerWindowsCredentialLock(data, path string, directory bool, size uint64) bool {
	return data != "" && !directory && size == 0 && (strings.EqualFold(path, filepath.Join(data, "shared", "credentials.store.lock")) || strings.EqualFold(path, filepath.Join(data, "shared", "credentials.operation.lock")))
}

func controllerWindowsCapture(account *controllerAccountIdentity, bindings []controllerAnchorBinding, version int, created map[string]bool, pins map[string]*controllerWindowsProof) ([]controllerPrivacyEntry, error) {
	entries := []controllerPrivacyEntry{}
	roots := []string{}
	mutableRoots := map[string]bool{}
	credentialData := ""
	data, err := controllerAccountData(account)
	if err != nil {
		return nil, err
	}
	for _, binding := range bindings {
		if binding.Role == "userData" {
			credentialData = binding.Path
		}
		if binding.Role == "anchor" || version == 2 && binding.Role == "userData" {
			continue
		}
		mutable := binding.Role == "locator" && strings.EqualFold(binding.Path, filepath.Join(account.Home, ".restudio", "controller-owner")) || binding.Role == "userData" && strings.EqualFold(binding.Path, data) || binding.Role == "runtime" && (strings.EqualFold(binding.Path, data) || strings.HasPrefix(strings.ToLower(binding.Path), strings.ToLower(data)+`\`))
		roots = append(roots, binding.Path)
		mutableRoots[binding.Path] = mutableRoots[binding.Path] || mutable
	}
	if version == 2 {
		for _, binding := range bindings {
			if binding.Role != "userData" {
				continue
			}
			for _, relative := range []string{".sys_internal_cache", "shared/credentials.store", "shared/credentials.store.bak", "shared/credentials.store.lock", "shared/credentials.operation.lock"} {
				path := filepath.Join(binding.Path, filepath.FromSlash(relative))
				if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
					continue
				} else if err != nil {
					return nil, err
				}
				roots = append(roots, path)
				mutableRoots[path] = strings.EqualFold(binding.Path, data)
			}
		}
	}
	sort.Slice(roots, func(i, j int) bool { return len(roots[i]) < len(roots[j]) })
	covered := []string{}
	for _, root := range roots {
		skip := false
		for _, parent := range covered {
			if strings.EqualFold(root, parent) || strings.HasPrefix(strings.ToLower(root), strings.ToLower(parent)+`\`) {
				skip = true
				break
			}
		}
		if !skip {
			covered = append(covered, root)
		}
	}
	deadline := time.Now().Add(2 * time.Minute)
	budget := 0
	var visit func(string, int, bool) error
	visit = func(path string, depth int, mutable bool) error {
		if depth > 128 || len(entries) >= 65536 || time.Now().After(deadline) {
			return errors.New("Controller Privacy Preflight Exceeds Its Bound. Preserve Recovery")
		}
		information, err := os.Lstat(path)
		if err != nil {
			return err
		}
		gate := path == filepath.Join(account.LocatorDirectory, "account.gate")
		for _, binding := range bindings {
			if binding.Role == "runtime" && (path == filepath.Join(binding.Path, "launch.lock") || path == filepath.Join(binding.Path, "service.lock")) {
				gate = true
			}
		}
		proof, err := controllerWindowsObjectAccess(path, information.IsDir(), false, !gate)
		if err != nil {
			return err
		}
		descriptor, err := controllerWindowsDescriptor(proof.handle())
		if err != nil {
			proof.close()
			return err
		}
		native := proof.information
		coordination := controllerWindowsCredentialLock(credentialData, path, information.IsDir(), uint64(native.FileSizeHigh)<<32|uint64(native.FileSizeLow))
		owner, _, err := descriptor.Owner()
		if err != nil || owner.String() != account.ID && ((!information.IsDir() && !coordination) || owner.String() != "S-1-5-18" && owner.String() != "S-1-5-32-544") {
			proof.close()
			return errors.New("Controller Product Data Contains A Foreign Owner")
		}
		if !mutable {
			if err := controllerWindowsStorageAccess(proof.handle(), account.ID, information.IsDir(), true, coordination); err != nil {
				proof.close()
				return errors.New("Custom Controller Storage Must Already Be Private. Preserve Its Permissions")
			}
		}

		original, err := controllerWindowsSecurity(descriptor)
		if err != nil {
			proof.close()
			return err
		}
		intended := original
		if mutable {
			intended, err = controllerWindowsIntended(descriptor, account.ID, information.IsDir())
			if err != nil {
				proof.close()
				return err
			}
		}
		entry := controllerPrivacyEntry{Path: path, Identity: proof.identity, Directory: information.IsDir(), Size: strconv.FormatUint(uint64(native.FileSizeHigh)<<32|uint64(native.FileSizeLow), 10), Modified: strconv.FormatUint(uint64(native.LastWriteTime.HighDateTime)<<32|uint64(native.LastWriteTime.LowDateTime), 10), OriginalSecurity: original, IntendedSecurity: intended, Created: created[path]}
		if pins != nil && pins[path] == nil {
			leaf := proof.handle()
			for index := len(proof.handles) - 2; index >= 0; index-- {
				windows.CloseHandle(proof.handles[index])
			}
			proof.handles = []windows.Handle{leaf}
			pins[path] = proof
		} else {
			proof.close()
		}
		budget += len(path) + len(entry.Identity) + len(original) + len(intended) + 256
		if budget > 60*1024*1024 {
			return errors.New("Controller Privacy Journal Exceeds Its Byte Bound")
		}
		entries = append(entries, entry)
		if information.IsDir() {
			children, err := os.ReadDir(path)
			if err != nil {
				return err
			}
			if len(children) > 65536-len(entries) {
				return errors.New("Controller Privacy Membership Exceeds Its Bound")
			}
			for _, child := range children {
				if err := visit(filepath.Join(path, child.Name()), depth+1, mutable); err != nil {
					return err
				}
			}
		}
		return nil
	}
	for _, root := range covered {
		if err := visit(root, 0, mutableRoots[root]); err != nil {
			return nil, err
		}
	}
	sort.Slice(entries, func(i, j int) bool { return entries[i].Path < entries[j].Path })
	return entries, nil
}
func controllerWindowsCheckJournal(account *controllerAccountIdentity, record *controllerAnchorRecord, journal *controllerPrivacyJournal, apply, final bool, pins map[string]*controllerWindowsProof) error {
	if journal.SchemaVersion != 1 || journal.AccountID != account.ID || journal.EnrollmentID != record.EnrollmentID || len(journal.Entries) == 0 || len(journal.Entries) > 65536 {
		return errors.New("Controller Enrollment Journal Shape Is Invalid")
	}
	observed, err := controllerWindowsCapture(account, record.RootBindings, record.SchemaVersion, nil, pins)
	if err != nil {
		return err
	}
	if len(observed) != len(journal.Entries) {
		return errors.New("Controller Product Data Membership Changed During Enrollment")
	}
	byPath := make(map[string]controllerPrivacyEntry, len(observed))
	for _, entry := range observed {
		byPath[entry.Path] = entry
	}
	credentialData := ""
	emptyLocks := map[string]bool{filepath.Join(account.LocatorDirectory, "account.gate"): true}
	for _, binding := range record.RootBindings {
		if binding.Role == "userData" {
			credentialData = binding.Path
		}
		if binding.Role == "runtime" {
			emptyLocks[filepath.Join(binding.Path, "service.lock")] = true
			emptyLocks[filepath.Join(binding.Path, "launch.lock")] = true
		}
	}
	deadline := time.Now().Add(2 * time.Minute)
	for _, entry := range journal.Entries {
		current, exists := byPath[entry.Path]
		if !exists {
			return errors.New("Controller Enrollment Journal Has Duplicate Or Unknown Membership")
		}
		delete(byPath, entry.Path)
		if current.Path != entry.Path || current.Identity != entry.Identity || current.Directory != entry.Directory {
			return errors.New("Controller Product Data Identity Changed During Enrollment")
		}
		emptyLock := entry.Size == "0" && (emptyLocks[entry.Path] || controllerWindowsCredentialLock(credentialData, entry.Path, entry.Directory, 0))
		if emptyLock && current.Size != "0" {
			return errors.New("Controller Coordination Lock Content Changed During Enrollment")
		}
		original, originalRaw, err := controllerWindowsDecodeSecurity(entry.OriginalSecurity)
		if err != nil {
			return err
		}
		intended, intendedRaw, err := controllerWindowsDecodeSecurity(entry.IntendedSecurity)
		if err != nil {
			return err
		}
		actual, actualRaw, err := controllerWindowsDecodeSecurity(current.OriginalSecurity)
		if err != nil {
			return err
		}
		if !controllerWindowsSameSecurity(actual, original) && !controllerWindowsSameSecurity(actual, intended) {
			return errors.New("Controller Product Data Security Changed Outside Enrollment")
		}
		if final && !controllerWindowsSameSecurity(actual, intended) {
			return errors.New("Controller Enrollment Final Security Proof Is Incomplete")
		}
		if apply && !controllerWindowsSameSecurity(actual, intended) {
			if time.Now().After(deadline) {
				return errors.New("Controller Privacy Transition Exceeds Its Deadline")
			}
			proof, err := controllerWindowsObject(entry.Path, entry.Directory, true)
			if err != nil {
				return err
			}

			if emptyLock && (proof.information.FileSizeHigh != 0 || proof.information.FileSizeLow != 0) {
				proof.close()
				return errors.New("Controller Coordination Lock Content Changed Before Transition")
			}
			if proof.identity != entry.Identity {
				proof.close()
				return errors.New("Controller Privacy Object Changed Before Security Transition")
			}
			before, err := controllerWindowsDescriptor(proof.handle())
			if err != nil {
				proof.close()
				return err
			}
			if !controllerWindowsSameSecurity(before, original) && !controllerWindowsSameSecurity(before, intended) {
				proof.close()
				return errors.New("Controller Privacy Security Changed Before Transition")
			}
			err = controllerWindowsSetSecurity(proof.handle(), entry.IntendedSecurity)
			proof.close()
			if err != nil {
				return err
			}
		}
		_ = originalRaw
		_ = intendedRaw
		_ = actualRaw
	}
	return nil
}
func controllerWindowsEnsure(account *controllerAccountIdentity) error {
	record, err := controllerWindowsReadAnchor(account)
	if err != nil {
		return err
	}
	if record != nil && record.State == "READY" {
		return nil
	}
	if record != nil && record.SchemaVersion == 1 {
		return errors.New("Original Storage Hardening Requires Explicit Recovery")
	}
	layout, layoutRaw, err := controllerWindowsRoots(account)
	if err != nil {
		return err
	}
	data, err := controllerAccountData(account)
	if err != nil {
		return err
	}
	created := map[string]bool{}
	for _, path := range []string{layout.UserDataPath, layout.RuntimePath, account.LocatorDirectory} {
		allowed := path == data || strings.HasPrefix(strings.ToLower(path), strings.ToLower(data)+`\`) || path == filepath.Join(account.Home, ".restudio", "controller-owner")
		if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
			if !allowed {
				return errors.New("Custom Controller Storage Is Missing. Preserve Its Original Path")
			}
			if err := controllerWindowsMakePath(path, created); err != nil {
				return err
			}
		} else if err != nil {
			return err
		}
	}
	launchPath := filepath.Join(layout.RuntimePath, "launch.lock")
	servicePath := filepath.Join(layout.RuntimePath, "service.lock")
	launch, err := controllerWindowsGate(launchPath, true)
	if err != nil {
		return err
	}
	defer launch()
	service, err := controllerWindowsGate(servicePath, true)
	if err != nil {
		return controllerUnavailable("WINDOWS_ORIGINAL_CONTROLLER", "Retire The Exact Original Controller Before Private Storage Enrollment")
	}
	defer service()
	settledLayout, settledRaw, err := controllerWindowsRoots(account)
	if err != nil {
		return err
	}
	if layout.RuntimePath != settledLayout.RuntimePath || layout.UserDataPath != settledLayout.UserDataPath || layout.InstallPath != settledLayout.InstallPath {
		return errors.New("Original Controller Layout Changed Before Quiescence")
	}
	layout = settledLayout
	layoutRaw = settledRaw
	if record != nil {
		if record.LayoutBase64 != "" {
			sealed, err := base64.StdEncoding.DecodeString(record.LayoutBase64)
			if err != nil || !bytes.Equal(sealed, layoutRaw) {
				return errors.New("Pending Original Controller Layout Changed")
			}
		}
	}
	if record == nil {
		if err := controllerWindowsPublishRetirement(account, layout, created); err != nil {
			return err
		}
	} else if record.RetirementSHA256 != "" {
		raw, err := readControllerBytes(filepath.Join(layout.InstallPath, "legacy-retirement.json"), 65536)
		if err != nil || controllerBytesDigest(raw) != record.RetirementSHA256 {
			return errors.New("Pending Original Retirement Receipt Changed")
		}
	}
	pins := map[string]*controllerWindowsProof{}
	defer func() {
		for _, proof := range pins {
			proof.close()
		}
	}()
	retained := []*controllerWindowsProof{}
	defer func() {
		for index := len(retained) - 1; index >= 0; index-- {
			retained[index].close()
		}
	}()
	if record != nil {
		for _, binding := range record.RootBindings {
			proof, err := controllerWindowsObject(binding.Path, true, false)
			if err != nil {
				return err
			}
			if proof.identity != binding.Identity {
				proof.close()
				return errors.New("Pending Enrollment Native Root Changed")
			}
			retained = append(retained, proof)
		}
	}
	if record == nil {
		stage, err := controllerWindowsStage(account)
		if err != nil {
			return err
		}
		bindings := []controllerAnchorBinding{}
		for _, item := range []struct{ role, path string }{{"anchor", account.AnchorDirectory}, {"locator", account.LocatorDirectory}, {"runtime", layout.RuntimePath}, {"userData", layout.UserDataPath}} {
			proof, err := controllerWindowsObject(item.path, true, false)
			if err != nil {
				return err
			}
			bindings = append(bindings, controllerAnchorBinding{item.role, item.path, proof.identity})
			retained = append(retained, proof)
		}
		journalPath := filepath.Join(account.AnchorDirectory, "journal-"+stage.EnrollmentID+".json")
		var raw []byte
		if _, err := os.Lstat(journalPath); err == nil {
			raw, err = controllerWindowsRead(journalPath, 64*1024*1024)
			if err != nil {
				return err
			}
			var journal controllerPrivacyJournal
			if err := decodeControllerRecord(raw, &journal, []string{"schemaVersion", "accountId", "enrollmentId", "entries"}); err != nil {
				return err
			}
			pending := &controllerAnchorRecord{SchemaVersion: 2, AccountID: account.ID, EnrollmentID: stage.EnrollmentID, RootBindings: bindings}
			if err := controllerWindowsCheckJournal(account, pending, &journal, false, false, pins); err != nil {
				return err
			}
		} else if errors.Is(err, os.ErrNotExist) {
			entries, err := controllerWindowsCapture(account, bindings, 2, created, pins)
			if err != nil {
				return err
			}
			journal := controllerPrivacyJournal{1, account.ID, stage.EnrollmentID, entries}
			raw, err = json.Marshal(&journal)
			if err != nil {
				return err
			}
			if len(raw) > 64*1024*1024 {
				return errors.New("Controller Privacy Journal Exceeds Its Byte Bound")
			}
			if err := controllerWindowsWriteBytes(journalPath, raw, false); err != nil {
				return err
			}
		} else {
			return err
		}
		retirement := ""
		if prior, err := readControllerBytes(filepath.Join(layout.InstallPath, "legacy-retirement.json"), 65536); err == nil {
			retirement = controllerBytesDigest(prior)
		} else if !errors.Is(err, os.ErrNotExist) {
			return err
		}
		record = &controllerAnchorRecord{SchemaVersion: 2, AccountID: account.ID, EnrollmentID: stage.EnrollmentID, State: "ENROLLING", RootBindings: bindings, JournalSHA256: controllerBytesDigest(raw), RetirementSHA256: retirement, Revision: "1"}
		if len(layoutRaw) != 0 {
			record.LayoutBase64 = base64.StdEncoding.EncodeToString(layoutRaw)
			record.LayoutSHA256 = controllerBytesDigest(layoutRaw)
		}
		if err := controllerWindowsWrite(filepath.Join(account.AnchorDirectory, "anchor.json"), record, false); err != nil {
			return err
		}
	}
	raw, err := controllerWindowsRead(filepath.Join(account.AnchorDirectory, "journal-"+record.EnrollmentID+".json"), 64*1024*1024)
	if err != nil || controllerBytesDigest(raw) != record.JournalSHA256 {
		return errors.New("Controller Original Enrollment Journal Changed")
	}
	var journal controllerPrivacyJournal
	if err := decodeControllerRecord(raw, &journal, []string{"schemaVersion", "accountId", "enrollmentId", "entries"}); err != nil {
		return err
	}
	if err := controllerWindowsCheckJournal(account, record, &journal, true, false, pins); err != nil {
		return err
	}
	if err := controllerWindowsCheckJournal(account, record, &journal, false, true, pins); err != nil {
		return err
	}
	for _, binding := range record.RootBindings {
		proof, err := controllerWindowsObject(binding.Path, true, false)
		if err != nil {
			return err
		}
		if record.SchemaVersion == 1 || binding.Role != "userData" {
			err = controllerWindowsPrivateHandle(proof.handle(), account.ID, true)
		}
		proof.close()
		if err != nil {
			return err
		}
	}
	record.State = "READY"
	revision, err := strconv.ParseUint(record.Revision, 10, 64)
	if err != nil || revision == ^uint64(0) {
		return errors.New("Controller Anchor Revision Is Exhausted")
	}
	record.Revision = strconv.FormatUint(revision+1, 10)
	return controllerWindowsWrite(filepath.Join(account.AnchorDirectory, "anchor.json"), record, true)
}
func controllerAccountPrepare(account *controllerAccountIdentity) error {
	if err := controllerWindowsEnsure(account); err != nil {
		return err
	}
	return resumeControllerAccountLayout(filepath.Join(account.LocatorDirectory, "installation"), account)
}
func controllerAccountVerifyLayout(root string, raw []byte) error {
	if capability := controllerWindowsLegacy; capability != nil && capability.root == root {
		var layout controllerAccountLayout
		if err := decodeControllerRecord(raw, &layout, []string{"schemaVersion", "accountId", "layoutId", "runtimePath", "userDataPath", "installPath"}); err != nil {
			return err
		}
		if capability.layout.LayoutID != "" && layout != capability.layout {
			return errors.New("Original Owner Layout Changed During Retirement")
		}
		return nil
	}
	account, err := controllerWindowsAccount()
	if err != nil {
		return err
	}
	record, err := controllerWindowsReadAnchor(account)
	if err != nil {
		return err
	}
	if record == nil || record.State != "READY" || record.LayoutSHA256 == "" || controllerBytesDigest(raw) != record.LayoutSHA256 {
		return errors.New("Controller Layout Has No Matching READY Anchor Admission")
	}
	return nil
}
func controllerAccountPublishLayout(account *controllerAccountIdentity, raw []byte) error {
	record, err := controllerWindowsReadAnchor(account)
	if err != nil {
		return err
	}
	if record == nil || record.State != "READY" {
		return errors.New("Controller Layout Requires READY Account Admission")
	}
	layout, err := parseControllerAccountLayout(filepath.Join(account.LocatorDirectory, "installation"), raw)
	if err != nil {
		return err
	}
	expected := map[string]string{"anchor": account.AnchorDirectory, "locator": account.LocatorDirectory, "runtime": layout.RuntimePath, "userData": layout.UserDataPath}
	for _, binding := range record.RootBindings {
		if binding.Path != expected[binding.Role] {
			return errors.New("Controller Anchor Layout Root Bindings Changed")
		}
	}
	if record.LayoutSHA256 != "" && record.LayoutSHA256 != controllerBytesDigest(raw) {
		return errors.New("The Original Anchored Controller Layout Must Remain Unchanged")
	}
	if record.LayoutSHA256 == controllerBytesDigest(raw) {
		return nil
	}
	revision, err := strconv.ParseUint(record.Revision, 10, 64)
	if err != nil || revision == ^uint64(0) {
		return errors.New("Controller Anchor Revision Is Exhausted")
	}
	record.LayoutBase64 = base64.StdEncoding.EncodeToString(raw)
	record.LayoutSHA256 = controllerBytesDigest(raw)
	record.Revision = strconv.FormatUint(revision+1, 10)
	return controllerWindowsWrite(filepath.Join(account.AnchorDirectory, "anchor.json"), record, true)
}

func controllerStagingDirectory(account *controllerAccountIdentity) string {
	return filepath.Join(account.AnchorDirectory, "temporary")
}
func controllerCreateFile(path string, mode os.FileMode) (*os.File, error) {
	sid := controllerCurrentAccountID()
	descriptor, err := windows.SecurityDescriptorFromString("O:" + sid + "D:P(A;;FA;;;" + sid + ")(A;;FA;;;SY)(A;;FA;;;BA)")
	if err != nil {
		return nil, err
	}
	attributes := &windows.SecurityAttributes{Length: uint32(unsafe.Sizeof(windows.SecurityAttributes{})), SecurityDescriptor: descriptor}
	handle, err := windows.CreateFile(windows.StringToUTF16Ptr(path), windows.GENERIC_WRITE|windows.GENERIC_READ|windows.READ_CONTROL, windows.FILE_SHARE_READ, attributes, windows.CREATE_NEW, windows.FILE_FLAG_OPEN_REPARSE_POINT, 0)
	if err != nil {
		return nil, err
	}
	return os.NewFile(uintptr(handle), path), nil
}
func controllerCreateTemporary(directory, prefix string) (*os.File, error) {
	id, err := controllerUUID()
	if err != nil {
		return nil, err
	}
	return controllerCreateFile(filepath.Join(directory, prefix+id), 0600)
}

type controllerWindowsLegacyCapability struct {
	root     string
	evidence string
	layout   controllerAccountLayout
	bindings []controllerAnchorBinding
	proofs   []*controllerWindowsProof
}

var controllerWindowsLegacy *controllerWindowsLegacyCapability

func controllerLegacyAdmission(account *controllerAccountIdentity, staged, digest string) (string, string, string, error) {
	if staged == "" {
		root, err := controllerInstallRoot()
		return root, root, filepath.Join(root, "releases", digest, "manifest.json"), err
	}
	record, err := controllerWindowsReadAnchor(account)
	if err != nil {
		return "", "", "", err
	}
	if record != nil && record.State != "READY" {
		return "", "", "", errors.New("Pending Privacy Enrollment Cannot Retire Another Original Owner")
	}
	stage, err := controllerWindowsStage(account)
	if err != nil {
		return "", "", "", err
	}
	request := filepath.Dir(staged)
	evidence := request
	if filepath.Base(filepath.Dir(request)) == "packages" && controllerDigest(filepath.Base(request)) {
		if filepath.Base(request) != digest {
			return "", "", "", errors.New("Original Owner Package Identity Changed")
		}
		evidence = filepath.Dir(filepath.Dir(request))
	}
	if record == nil && filepath.Base(evidence) != stage.EnrollmentID {
		return "", "", "", errors.New("Original Owner Staging Enrollment Changed")
	}
	if filepath.Base(staged) != "manifest.json" || filepath.Dir(evidence) != controllerStagingDirectory(account) || !controllerActivationPattern.MatchString(filepath.Base(evidence)) {
		return "", "", "", errors.New("Staged Manifest Is Outside Its Private Account Request")
	}
	paths := []string{account.AnchorDirectory, controllerStagingDirectory(account), evidence}
	if request != evidence {
		paths = append(paths, filepath.Dir(request), request)
	}
	for _, path := range paths {
		proof, err := controllerWindowsObject(path, true, false)
		if err != nil {
			return "", "", "", err
		}
		err = controllerWindowsPrivateHandle(proof.handle(), account.ID, true)
		proof.close()
		if err != nil {
			return "", "", "", err
		}
	}
	raw, err := controllerWindowsRead(staged, controllerManifestLimit)
	if err != nil || controllerBytesDigest(raw) != digest {
		return "", "", "", errors.New("Staged Authenticated Manifest Changed")
	}
	manifest, _, err := readControllerManifest(staged, digest)
	if err != nil {
		return "", "", "", err
	}
	executable, err := os.Executable()
	if err != nil {
		return "", "", "", err
	}
	if filepath.Dir(executable) != filepath.Dir(staged) {
		return "", "", "", errors.New("Original Owner Broker Is Outside Its Authenticated Staging Request")
	}
	if err := verifyControllerFile(executable, manifest.Bootstrap.SHA256, manifest.Bootstrap.Bytes); err != nil {
		return "", "", "", err
	}
	if record != nil {
		root := filepath.Join(account.LocatorDirectory, "installation")
		return root, root, staged, nil
	}
	layout, _, err := controllerWindowsRoots(account)
	if err != nil {
		return "", "", "", err
	}
	capability := &controllerWindowsLegacyCapability{root: layout.InstallPath, evidence: evidence, layout: *layout}
	for _, item := range []struct{ role, path string }{{"locator", account.LocatorDirectory}, {"runtime", layout.RuntimePath}, {"userData", layout.UserDataPath}} {
		proof, err := controllerWindowsObject(item.path, true, false)
		if errors.Is(err, windows.ERROR_FILE_NOT_FOUND) || errors.Is(err, windows.ERROR_PATH_NOT_FOUND) {
			continue
		}
		if err != nil {
			return "", "", "", err
		}
		descriptor, err := controllerWindowsDescriptor(proof.handle())
		if err != nil {
			proof.close()
			return "", "", "", err
		}
		owner, _, err := descriptor.Owner()
		if err != nil || owner.String() != account.ID && owner.String() != "S-1-5-18" && owner.String() != "S-1-5-32-544" {
			proof.close()
			return "", "", "", errors.New("Original Owner Native Root Belongs To Another Account")
		}
		capability.bindings = append(capability.bindings, controllerAnchorBinding{item.role, item.path, proof.identity})
		capability.proofs = append(capability.proofs, proof)
	}
	controllerWindowsLegacy = capability
	return capability.root, capability.evidence, staged, nil
}
func controllerOriginalLayout(root string, account *controllerAccountIdentity) (*controllerAccountLayout, []controllerProcessIdentity, error) {
	if controllerWindowsLegacy == nil {
		return controllerCandidateLayout(root, account)
	}
	layout := controllerWindowsLegacy.layout
	if layout.LayoutID == "" {
		id, err := controllerUUID()
		if err != nil {
			return nil, nil, err
		}
		layout.LayoutID = id
	}
	processes, err := controllerRecordedProcesses(&layout)
	return &layout, processes, err
}

func controllerLegacyEvidence(root string) string {
	if controllerWindowsLegacy != nil && controllerWindowsLegacy.root == root {
		return controllerWindowsLegacy.evidence
	}
	return root
}
func writeControllerLegacyJSON(root, name string, value any) error {
	if controllerWindowsLegacy != nil && controllerWindowsLegacy.root == root {
		raw, err := json.Marshal(value)
		if err != nil {
			return err
		}
		return controllerWindowsWriteBytes(filepath.Join(controllerWindowsLegacy.evidence, name), append(raw, '\n'), true)
	}
	return writeControllerJSON(root, name, value)
}
func controllerLegacyPublishLayout(account *controllerAccountIdentity, layout *controllerAccountLayout, processes []controllerProcessIdentity) error {
	if controllerWindowsLegacy == nil {
		return publishControllerAccountLayout(account, layout, processes)
	}
	if layout.AccountID != account.ID || layout.InstallPath != controllerWindowsLegacy.root {
		return errors.New("Original Owner Layout Publication Identity Changed")
	}
	raw, err := json.Marshal(layout)
	if err != nil {
		return err
	}
	return controllerWindowsWriteOriginal(filepath.Join(account.LocatorDirectory, "layout.json"), raw, false)
}
func controllerWindowsWriteOriginal(path string, raw []byte, replace bool) error {
	parent, err := controllerWindowsObject(filepath.Dir(path), true, false)
	if err != nil {
		return err
	}
	defer parent.close()
	descriptor, err := controllerWindowsDescriptor(parent.handle())
	if err != nil {
		return err
	}
	owner, _, err := descriptor.Owner()
	if err != nil || owner.String() != controllerCurrentAccountID() {
		return errors.New("Original Controller Metadata Parent Owner Changed")
	}
	id, err := controllerUUID()
	if err != nil {
		return err
	}
	temporary := filepath.Join(filepath.Dir(path), ".enrollment-"+filepath.Base(path)+"-"+id+".tmp")
	file, err := controllerCreateFile(temporary, 0600)
	if err != nil {
		return err
	}
	defer os.Remove(temporary)
	if _, err := file.Write(raw); err != nil {
		file.Close()
		return err
	}
	if err := file.Sync(); err != nil {
		file.Close()
		return err
	}
	if err := file.Close(); err != nil {
		return err
	}
	flags := uint32(windows.MOVEFILE_WRITE_THROUGH)
	if replace {
		flags |= windows.MOVEFILE_REPLACE_EXISTING
	}
	return windows.MoveFileEx(windows.StringToUTF16Ptr(temporary), windows.StringToUTF16Ptr(path), flags)
}
func controllerWindowsLegacyPath(path string) (bool, error) {
	capability := controllerWindowsLegacy
	if capability == nil {
		return false, nil
	}
	for _, binding := range capability.bindings {
		if strings.EqualFold(path, binding.Path) || strings.HasPrefix(strings.ToLower(path), strings.ToLower(binding.Path)+`\`) {
			proof, err := controllerWindowsObject(path, true, false)
			if err != nil {
				return false, err
			}
			defer proof.close()
			if proof.identity != binding.Identity && !strings.HasPrefix(proof.identity, binding.Identity+"/") {
				return false, errors.New("Original Owner Native Storage Changed")
			}
			descriptor, err := controllerWindowsDescriptor(proof.handle())
			if err != nil {
				return false, err
			}
			owner, _, err := descriptor.Owner()
			if err != nil || owner.String() != controllerCurrentAccountID() && owner.String() != "S-1-5-18" && owner.String() != "S-1-5-32-544" {
				return false, errors.New("Original Owner Native Storage Owner Changed")
			}
			return true, nil
		}
	}
	return false, nil
}

func controllerWindowsPublishRetirement(account *controllerAccountIdentity, layout *controllerAccountLayout, created map[string]bool) error {
	stage, err := controllerWindowsStage(account)
	if err != nil {
		return err
	}
	evidence := filepath.Join(controllerStagingDirectory(account), stage.EnrollmentID)
	path := filepath.Join(evidence, "legacy-retirement.json")
	if _, err := os.Lstat(path); errors.Is(err, os.ErrNotExist) {
		return nil
	} else if err != nil {
		return err
	}
	raw, err := controllerWindowsRead(path, 65536)
	if err != nil {
		return err
	}
	var header struct {
		State    string                     `json:"state"`
		Original controllerLegacyInspection `json:"original"`
	}
	if err := json.Unmarshal(raw, &header); err != nil {
		return err
	}
	if header.State != "TERMINAL" || header.Original.Layout != *layout {
		return errors.New("Staged Original Retirement Does Not Match The Quiesced Layout")
	}
	priorCapability := controllerWindowsLegacy
	controllerWindowsLegacy = &controllerWindowsLegacyCapability{root: layout.InstallPath, evidence: evidence}
	receipt, err := readControllerLegacyRetirement(layout.InstallPath)
	controllerWindowsLegacy = priorCapability
	if err != nil || receipt == nil || receipt.State != "TERMINAL" {
		return errors.New("Staged Original Retirement Is Not Settled")
	}
	target := filepath.Join(layout.InstallPath, "legacy-retirement.json")
	if prior, err := readControllerBytes(target, 65536); err == nil {
		if !bytes.Equal(prior, raw) {
			return errors.New("Original Retirement Receipt Already Exists With Different Evidence")
		}
		return nil
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	if err := controllerWindowsMakePath(layout.InstallPath, created); err != nil {
		return err
	}
	if err := controllerWindowsWriteOriginal(target, raw, false); err != nil {
		return err
	}
	created[target] = true
	return nil
}

func controllerLegacyRevalidate(account *controllerAccountIdentity) error {
	capability := controllerWindowsLegacy
	if capability == nil {
		return nil
	}
	layout, _, err := controllerWindowsRoots(account)
	if err != nil {
		return err
	}
	if capability.layout.RuntimePath != layout.RuntimePath || capability.layout.UserDataPath != layout.UserDataPath || capability.root != layout.InstallPath || capability.layout.LayoutID != "" && capability.layout.LayoutID != layout.LayoutID {
		return errors.New("Original Owner Layout Changed Under Its Composite Gate")
	}
	for _, binding := range capability.bindings {
		proof, err := controllerWindowsObject(binding.Path, true, false)
		if err != nil {
			return err
		}
		same := proof.identity == binding.Identity
		proof.close()
		if !same {
			return errors.New("Original Owner Native Root Changed Under Its Composite Gate")
		}
	}
	return nil
}

var controllerWindowsLayoutResident = struct {
	sync.Mutex
	stamps map[string]string
}{stamps: map[string]string{}}

func controllerAccountResidentLayout(root string) (*controllerAccountLayout, bool, error) {
	if controllerWindowsLegacy != nil {
		return nil, false, nil
	}
	account, err := controllerWindowsAccount()
	if err != nil {
		return nil, true, err
	}
	record, err := controllerWindowsReadAnchor(account)
	if err != nil {
		return nil, true, err
	}
	if record == nil || record.State != "READY" || record.layout == nil {
		return nil, false, nil
	}
	layout := *record.layout
	if layout.InstallPath != root {
		return nil, true, errors.New("Controller Layout Install Path Changed")
	}
	path := filepath.Join(account.LocatorDirectory, "layout.json")
	stamp, err := controllerWindowsAnchorStamp(path)
	if err != nil {
		return nil, true, err
	}
	key := path + "|" + record.LayoutSHA256
	controllerWindowsLayoutResident.Lock()
	prior := controllerWindowsLayoutResident.stamps[key]
	controllerWindowsLayoutResident.Unlock()
	if stamp != prior {
		raw, err := controllerWindowsRead(path, 65536)
		if err != nil {
			return nil, true, err
		}
		after, err := controllerWindowsAnchorStamp(path)
		if err != nil || stamp != after || controllerBytesDigest(raw) != record.LayoutSHA256 {
			return nil, true, errors.New("Controller Original Layout Bytes Changed")
		}
		controllerWindowsLayoutResident.Lock()
		controllerWindowsLayoutResident.stamps[key] = stamp
		controllerWindowsLayoutResident.Unlock()
	}
	return &layout, true, nil
}

func controllerPrepareUploadFile(path string) error {
	if !filepath.IsAbs(path) || filepath.Clean(path) != path || strings.ContainsAny(path, "\x00\r\n") {
		return errors.New("Controller Upload Target Is Not Canonical")
	}
	account, err := controllerWindowsAccount()
	if err != nil {
		return err
	}
	if err := controllerWindowsReady(account); err != nil {
		return err
	}
	selected := filepath.Dir(path)
	admitted := false
	for depth := 0; depth < 128 && filepath.Dir(selected) != selected; depth++ {
		if filepath.Base(selected) == "files" {
			request := filepath.Dir(selected)
			parent := filepath.Dir(request)
			if controllerActivationPattern.MatchString(filepath.Base(request)) && (parent == controllerStagingDirectory(account) || parent == filepath.Join(account.LocatorDirectory, "installation", "uploads")) {
				admitted = true
				break
			}
		}
		selected = filepath.Dir(selected)
	}
	if !admitted {
		return errors.New("Controller Upload Target Is Outside Its Authenticated Sparse Request")
	}

	pinned, err := controllerWindowsObject(filepath.Dir(path), true, false)
	if err != nil {
		return err
	}
	defer pinned.close()
	if err := controllerWindowsPrivateHandle(pinned.handle(), account.ID, true); err != nil {
		return err
	}
	proof, err := controllerWindowsObject(path, false, false)
	if err == nil {
		defer proof.close()
		return controllerWindowsPrivateHandle(proof.handle(), controllerCurrentAccountID(), false)
	}
	if !errors.Is(err, windows.ERROR_FILE_NOT_FOUND) && !errors.Is(err, windows.ERROR_PATH_NOT_FOUND) && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	file, err := controllerCreateFile(path, 0600)
	if err != nil {
		return err
	}
	syncErr := file.Sync()
	closeErr := file.Close()
	if syncErr != nil {
		return syncErr
	}
	if closeErr != nil {
		return closeErr
	}
	return controllerSecretPath(path)
}

func controllerWindowsKnownStageEntry(account *controllerAccountIdentity, entry os.DirEntry) (bool, error) {
	name := entry.Name()
	pending := strings.HasPrefix(name, ".enrollment-staging.json-") && strings.HasSuffix(name, ".tmp")
	if name != "account.gate" && name != "temporary" && !pending {
		return false, errors.New("Uninitialized Controller Anchor Contains Existing State. Preserve Recovery")
	}
	if pending {
		id := strings.TrimSuffix(strings.TrimPrefix(name, ".enrollment-staging.json-"), ".tmp")
		if !controllerActivationPattern.MatchString(id) {
			return false, errors.New("Controller Staging Temporary Name Requires Recovery")
		}
	}
	directory := name == "temporary"
	proof, err := controllerWindowsObject(filepath.Join(account.AnchorDirectory, name), directory, false)
	if err != nil {
		return false, err
	}
	defer proof.close()
	if err := controllerWindowsAnchorOwner(proof.handle(), account.ID); err != nil {
		return false, err
	}
	if err := controllerWindowsPrivateHandle(proof.handle(), account.ID, directory); err != nil {
		return false, err
	}
	if directory {
		children, err := os.ReadDir(filepath.Join(account.AnchorDirectory, name))
		if err != nil || len(children) != 0 {
			return false, errors.New("Uninitialized Controller Temporary Storage Is Not Empty")
		}
	}
	return pending, nil
}
func controllerWindowsRecoverStage(account *controllerAccountIdentity, identity string) error {
	entries, err := os.ReadDir(account.AnchorDirectory)
	if err != nil {
		return err
	}
	if len(entries) > 4096 {
		return errors.New("Controller Staging Recovery Exceeds Its Entry Bound")
	}
	candidate := ""
	var candidateRaw []byte
	for _, entry := range entries {
		pending, err := controllerWindowsKnownStageEntry(account, entry)
		if err != nil {
			return err
		}
		if !pending {
			continue
		}
		path := filepath.Join(account.AnchorDirectory, entry.Name())
		raw, err := controllerWindowsRead(path, 65536)
		if err != nil {
			return err
		}
		var stage controllerAnchorStage
		if err := decodeControllerRecord(raw, &stage, []string{"schemaVersion", "accountId", "enrollmentId", "identity"}); err != nil {
			continue
		}
		if stage.SchemaVersion != 1 || stage.AccountID != account.ID || stage.Identity != identity || !controllerActivationPattern.MatchString(stage.EnrollmentID) {
			return errors.New("Private Staging Temporary Identity Changed")
		}
		if candidate != "" {
			if !bytes.Equal(candidateRaw, raw) {
				return errors.New("Multiple Original Staging Temporaries Require Recovery")
			}
			continue
		}
		candidate = path
		candidateRaw = raw
	}
	if candidate == "" {
		return nil
	}
	return controllerWindowsPromoteStage(candidate, filepath.Join(account.AnchorDirectory, "staging.json"), candidateRaw)
}
func controllerWindowsAnchorOwner(handle windows.Handle, sid string) error {
	descriptor, err := controllerWindowsDescriptor(handle)
	if err != nil {
		return err
	}
	owner, _, err := descriptor.Owner()
	if err != nil || owner.String() != sid {
		return errors.New("Controller Anchor Must Be Owned By The Actual SID")
	}
	return nil
}

func controllerWindowsPromoteStage(source, destination string, expected []byte) error {
	proof, err := controllerWindowsObject(source, false, false)
	if err != nil {
		return err
	}
	defer proof.close()
	before, err := controllerWindowsAnchorStamp(source)
	if err != nil {
		return err
	}
	handle, err := windows.CreateFile(windows.StringToUTF16Ptr(source), windows.GENERIC_READ|windows.GENERIC_WRITE|windows.READ_CONTROL, windows.FILE_SHARE_READ|windows.FILE_SHARE_DELETE, nil, windows.OPEN_EXISTING, windows.FILE_FLAG_OPEN_REPARSE_POINT, 0)
	if err != nil {
		return err
	}
	observed, err := controllerWindowsVolumePath(handle, source)
	if err != nil {
		windows.CloseHandle(handle)
		return err
	}
	serial, err := strconv.ParseUint(observed.VolumeSerial, 10, 64)
	if err != nil {
		windows.CloseHandle(handle)
		return err
	}
	leaf := strconv.FormatUint(serial, 16) + ":" + strings.ToLower(observed.FileID)
	if !strings.HasSuffix(proof.identity, "/"+leaf) {
		windows.CloseHandle(handle)
		return errors.New("Recovered Staging Native File Changed")
	}
	old := proof.handles[len(proof.handles)-1]
	proof.handles[len(proof.handles)-1] = handle
	windows.CloseHandle(old)
	if err := controllerWindowsPrivateHandle(handle, controllerCurrentAccountID(), false); err != nil {
		return err
	}
	raw, err := readControllerBytes(source, 65536)
	if err != nil || !bytes.Equal(raw, expected) {
		return errors.New("Recovered Staging Bytes Changed")
	}
	if err := windows.FlushFileBuffers(handle); err != nil {
		return err
	}
	after, err := controllerWindowsAnchorStamp(source)
	if err != nil || before != after {
		return errors.New("Recovered Staging Stamp Changed")
	}
	return windows.MoveFileEx(windows.StringToUTF16Ptr(source), windows.StringToUTF16Ptr(destination), windows.MOVEFILE_WRITE_THROUGH)
}

func controllerOriginalBrokers(account *controllerAccountIdentity) error {
	if controllerWindowsLegacy != nil {
		return nil
	}
	return controllerPersistentInventory(account)
}

func controllerOriginalDiscovery(path string) error {
	capability := controllerWindowsLegacy
	if capability == nil {
		return controllerSecretPath(path)
	}
	if path != filepath.Join(capability.layout.RuntimePath, "controller.properties") {
		return errors.New("Original Discovery Is Outside Its Selected Runtime")
	}
	proof, err := controllerWindowsObjectAccess(path, false, true, true)
	if err != nil {
		return err
	}
	defer proof.close()
	descriptor, err := controllerWindowsDescriptor(proof.handle())
	if err != nil {
		return err
	}
	owner, _, err := descriptor.Owner()
	if err != nil || owner.String() != controllerCurrentAccountID() {
		return errors.New("Original Discovery Account Owner Changed")
	}
	if err := controllerWindowsPrivateHandle(proof.handle(), owner.String(), false); err == nil {
		return nil
	}
	original, err := controllerWindowsSecurity(descriptor)
	if err != nil {
		return err
	}
	intended, err := controllerWindowsIntended(descriptor, owner.String(), false)
	if err != nil {
		return err
	}
	journal := map[string]any{"schemaVersion": 1, "path": path, "identity": proof.identity, "originalSecurity": original, "intendedSecurity": intended}
	evidence := filepath.Join(capability.evidence, "discovery-security-"+controllerBytesDigest([]byte(proof.identity))+".json")
	raw, err := json.Marshal(journal)
	if err != nil {
		return err
	}
	if prior, err := controllerWindowsRead(evidence, 65536); err == nil {
		var recorded struct {
			SchemaVersion int    `json:"schemaVersion"`
			Path          string `json:"path"`
			Identity      string `json:"identity"`
			Original      string `json:"originalSecurity"`
			Intended      string `json:"intendedSecurity"`
		}
		if err := decodeControllerRecord(prior, &recorded, []string{"schemaVersion", "path", "identity", "originalSecurity", "intendedSecurity"}); err != nil {
			return err
		}
		before, _, err := controllerWindowsDecodeSecurity(recorded.Original)
		if err != nil || recorded.SchemaVersion != 1 || recorded.Path != path || recorded.Identity != proof.identity || !controllerWindowsSameSecurity(before, descriptor) || recorded.Intended != intended {
			return errors.New("Original Discovery Security Journal Changed")
		}
	} else if errors.Is(err, os.ErrNotExist) {
		if err := controllerWindowsWriteBytes(evidence, raw, false); err != nil {
			return err
		}
	} else {
		return err
	}
	if err := controllerWindowsSetSecurity(proof.handle(), intended); err != nil {
		return err
	}
	return controllerWindowsPrivateHandle(proof.handle(), owner.String(), false)
}

func controllerOriginalReceipt(account *controllerAccountIdentity, layout *controllerAccountLayout) error {
	if controllerWindowsLegacy == nil {
		return nil
	}
	return controllerWindowsPublishRetirement(account, layout, map[string]bool{})
}

func controllerRetireStoppedDiscovery(account *controllerAccountIdentity, root, digest, expected string, expires int64) (any, error) {
	capability := controllerWindowsLegacy
	if capability == nil || capability.root != root || capability.layout.AccountID != account.ID {
		return nil, errors.New("Stopped Discovery Requires Its Original Private Enrollment")
	}
	prior, err := readControllerLegacyRetirement(root)
	if err != nil {
		return nil, err
	}
	if prior != nil {
		return nil, errors.New("Original Controller Retirement Must Keep Its Original Recovery")
	}
	layout := capability.layout
	launch, err := controllerWindowsGate(filepath.Join(layout.RuntimePath, "launch.lock"), false)
	if err != nil {
		return nil, err
	}
	defer launch()
	service, err := controllerWindowsGate(filepath.Join(layout.RuntimePath, "service.lock"), false)
	if err != nil {
		return nil, err
	}
	defer service()
	if err := controllerLegacyRevalidate(account); err != nil {
		return nil, err
	}
	if err := controllerLegacyRuntime(layout.RuntimePath); err != nil {
		return nil, err
	}
	discovery, err := readControllerLegacyDiscovery(layout.RuntimePath)
	if err != nil {
		return nil, err
	}
	if discovery.Protocol != 6 || discovery.SHA256 != expected {
		return nil, errors.New("Stopped Discovery Does Not Match Its Original Legacy Registration")
	}
	if err := controllerOriginalBrokers(account); err != nil {
		return nil, err
	}
	source := filepath.Join(layout.RuntimePath, "controller.properties")
	proof, err := controllerWindowsObjectAccess(source, false, false, true)
	if err != nil {
		return nil, err
	}
	defer proof.close()
	leaf := proof.handles[len(proof.handles)-1]
	proof.handles = proof.handles[:len(proof.handles)-1]
	if err := windows.CloseHandle(leaf); err != nil {
		return nil, err
	}
	handle, err := windows.CreateFile(windows.StringToUTF16Ptr(source), windows.GENERIC_READ|windows.READ_CONTROL|windows.DELETE,
		windows.FILE_SHARE_READ, nil, windows.OPEN_EXISTING, windows.FILE_FLAG_OPEN_REPARSE_POINT, 0)
	if err != nil {
		return nil, err
	}
	proof.handles = append(proof.handles, handle)
	var info windows.ByHandleFileInformation
	if err := windows.GetFileInformationByHandle(handle, &info); err != nil {
		return nil, err
	}
	before := proof.information
	if info.VolumeSerialNumber != before.VolumeSerialNumber || info.FileIndexHigh != before.FileIndexHigh || info.FileIndexLow != before.FileIndexLow ||
		info.NumberOfLinks != 1 || info.FileAttributes&(windows.FILE_ATTRIBUTE_REPARSE_POINT|windows.FILE_ATTRIBUTE_DIRECTORY) != 0 {
		return nil, errors.New("Stopped Discovery Native Identity Changed")
	}
	if err := controllerWindowsPrivateHandle(handle, account.ID, false); err != nil {
		return nil, err
	}
	raw := make([]byte, 16385)
	used := 0
	for used < len(raw) {
		var count uint32
		err := windows.ReadFile(handle, raw[used:], &count, nil)
		used += int(count)
		if err != nil && !errors.Is(err, windows.ERROR_HANDLE_EOF) {
			return nil, err
		}
		if err != nil || count == 0 {
			break
		}
	}
	if used > 16384 {
		return nil, errors.New("Stopped Discovery Exceeds Its Limit")
	}
	raw = raw[:used]
	if controllerBytesDigest(raw) != expected {
		return nil, errors.New("Stopped Discovery Bytes Changed")
	}
	receipt, err := json.Marshal(map[string]any{"schemaVersion": 1, "state": "STORED", "accountId": account.ID,
		"runtimePath": layout.RuntimePath, "discoverySha256": expected, "identity": proof.identity, "manifestSha256": digest})
	if err != nil {
		return nil, err
	}
	for _, file := range []struct {
		name  string
		bytes []byte
	}{{"stopped-discovery.properties", raw}, {"stopped-discovery.json", receipt}} {
		path := filepath.Join(capability.evidence, file.name)
		if existing, err := controllerWindowsRead(path, 65536); err == nil {
			if !bytes.Equal(existing, file.bytes) {
				return nil, errors.New("Original Stopped Discovery Evidence Changed")
			}
		} else if errors.Is(err, os.ErrNotExist) {
			if err := controllerWindowsWriteBytes(path, file.bytes, false); err != nil {
				return nil, err
			}
		} else {
			return nil, err
		}
	}
	if time.Now().UnixMilli() >= expires {
		return nil, errors.New("Stopped Controller Recovery Deadline Expired")
	}
	if err := controllerLegacyRevalidate(account); err != nil {
		return nil, err
	}
	if err := controllerLegacyRuntime(layout.RuntimePath); err != nil {
		return nil, err
	}
	disposition := uint32(1)
	if err := windows.SetFileInformationByHandle(handle, windows.FileDispositionInfo, (*byte)(unsafe.Pointer(&disposition)), 4); err != nil {
		return nil, err
	}
	proof.handles = proof.handles[:len(proof.handles)-1]
	if err := windows.CloseHandle(handle); err != nil {
		return nil, err
	}
	if _, err := os.Lstat(source); !errors.Is(err, os.ErrNotExist) {
		return nil, errors.New("Stopped Discovery Removal Was Not Confirmed")
	}
	return map[string]string{"state": "NONE", "retirementSha256": controllerBytesDigest(receipt)}, nil
}

func controllerAdoptStoppedRuntime(root, runtimeDir string) (bool, error) {
	account, err := controllerAccount()
	if err != nil {
		return false, err
	}
	record, err := controllerWindowsReadAnchor(account)
	if err != nil {
		return false, err
	}
	if record == nil || record.State != "READY" || record.RetirementSHA256 == "" {
		return false, nil
	}
	if record.layout == nil || record.layout.InstallPath != root || record.layout.RuntimePath != runtimeDir {
		return false, errors.New("Stopped Controller Enrollment Layout Changed")
	}
	evidence := filepath.Join(controllerStagingDirectory(account), record.EnrollmentID)
	raw, err := controllerWindowsRead(filepath.Join(evidence, "stopped-discovery.json"), 65536)
	if errors.Is(err, os.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if controllerBytesDigest(raw) != record.RetirementSHA256 {
		return false, errors.New("Stopped Controller Enrollment Receipt Changed")
	}
	var receipt struct {
		SchemaVersion   int    `json:"schemaVersion"`
		State           string `json:"state"`
		AccountID       string `json:"accountId"`
		RuntimePath     string `json:"runtimePath"`
		DiscoverySHA256 string `json:"discoverySha256"`
		Identity        string `json:"identity"`
		ManifestSHA256  string `json:"manifestSha256"`
	}
	if err := decodeControllerRecord(raw, &receipt, []string{"schemaVersion", "state", "accountId", "runtimePath", "discoverySha256", "identity", "manifestSha256"}); err != nil {
		return false, err
	}
	if receipt.SchemaVersion != 1 || receipt.State != "STORED" || receipt.AccountID != account.ID || receipt.RuntimePath != runtimeDir || !controllerDigest(receipt.DiscoverySHA256) || !controllerDigest(receipt.ManifestSHA256) {
		return false, errors.New("Stopped Controller Enrollment Receipt Is Invalid")
	}
	proof, err := controllerWindowsObject(runtimeDir, true, false)
	if err != nil {
		return false, err
	}
	defer proof.close()
	if !strings.HasPrefix(receipt.Identity, proof.identity+"/") || strings.Count(receipt.Identity, "/") != strings.Count(proof.identity, "/")+1 {
		return false, errors.New("Stopped Controller Original Runtime Identity Changed")
	}
	archived, err := controllerWindowsRead(filepath.Join(evidence, "stopped-discovery.properties"), 16384)
	if err != nil {
		return false, err
	}
	if controllerBytesDigest(archived) != receipt.DiscoverySHA256 {
		return false, errors.New("Stopped Controller Discovery Archive Changed")
	}
	launch, err := controllerWindowsGate(filepath.Join(runtimeDir, "launch.lock"), false)
	if err != nil {
		return false, err
	}
	defer launch()
	if err := controllerLegacyRuntime(runtimeDir); err != nil {
		return false, err
	}
	if _, err := os.Lstat(filepath.Join(runtimeDir, "controller.properties")); !errors.Is(err, os.ErrNotExist) {
		return false, errors.New("Stopped Controller Discovery Recovery Is Incomplete")
	}
	entries, err := os.ReadDir(runtimeDir)
	if err != nil {
		return false, err
	}
	for _, entry := range entries {
		info, err := entry.Info()
		if err != nil {
			return false, err
		}
		switch entry.Name() {
		case "controller-classpath", "logs":
			if info.IsDir() {
				continue
			}
		case "controller.args", "controller-child.args", "controller.log":
			if info.Mode().IsRegular() {
				continue
			}
		case "launch.lock", "service.lock", "controller-launch.log":
			if info.Mode().IsRegular() && info.Size() == 0 {
				continue
			}
		}
		return false, errors.New("Stopped Controller Runtime Has Unrecognized Authority. Preserve Owner Recovery")
	}
	return true, nil
}

func controllerLayoutRootIdentity(path string) (string, error) {
	proof, err := controllerWindowsObject(path, true, false)
	if err != nil {
		return "", err
	}
	defer proof.close()
	if err := controllerSecurePath(path, true); err != nil {
		return "", err
	}
	return proof.identity, nil
}

func controllerCommitNewFile(source, destination string) error {
	return windows.MoveFileEx(windows.StringToUTF16Ptr(source), windows.StringToUTF16Ptr(destination), windows.MOVEFILE_WRITE_THROUGH)
}
