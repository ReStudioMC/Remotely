package main

import (
	"bytes"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

func scopedExecutionEnrollment(account *controllerAccountIdentity, path string) ([]byte, string, error) {
	record, err := controllerWindowsReadAnchor(account)
	if err != nil || record == nil || !record.scoped || record.State != "READY" {
		return nil, "", errors.New("Windows Execution Host Requires A Sealed Scoped Enrollment")
	}
	sealed, err := base64.StdEncoding.DecodeString(record.LayoutBase64)
	if err != nil {
		return nil, "", err
	}
	enrollment, err := parseScopedExecutionEnrollment(sealed, account.ID)
	if err != nil {
		return nil, "", err
	}
	expected := sealed
	if len(enrollment.original) != 0 {
		expected = enrollment.original
	}
	raw, stamp, err := readScopedExecutionDocument(path)
	if err != nil || !bytes.Equal(raw, expected) {
		return nil, "", errors.New("Original Scoped Enrollment Does Not Match The Windows Anchor")
	}
	return sealed, stamp, nil
}

func (a *scopedExecutionAuthority) requirePartition(enrolled scopedExecutionEnrollmentRecord) error {
	directory := filepath.Join(a.locator, "product-partitions", enrolled.partitionID)
	path := filepath.Join(directory, "partition.json")
	raw, stamp, err := readScopedExecutionDocument(path)
	if err != nil || controllerBytesDigest(raw) != enrolled.partitionHash {
		return errors.New("Scoped Execution Partition Does Not Match The Windows Anchor")
	}
	var manifest struct {
		Schema        int    `json:"schema"`
		Account       string `json:"account"`
		Enrollment    string `json:"enrollment"`
		Channel       string `json:"channel"`
		MovedChannel  string `json:"movedChannel"`
		Service       string `json:"service"`
		MovedLayout   string `json:"movedLayout"`
		MovedNativeID string `json:"movedNativeId"`
		MovedService  string `json:"movedService"`
	}
	if json.Unmarshal(raw, &manifest) != nil || manifest.Schema != 1 || manifest.Account != a.account || manifest.Enrollment != enrolled.ID ||
		manifest.Channel != enrolled.channel || manifest.Service != enrolled.service || !controllerActivationPattern.MatchString(manifest.MovedLayout) ||
		!controllerActivationPattern.MatchString(manifest.MovedService) || manifest.MovedService == manifest.Service ||
		manifest.MovedChannel != "stable" && manifest.MovedChannel != "development" {
		return errors.New("Scoped Execution Partition Identity Is Invalid")
	}
	readyPath := filepath.Join(directory, "partition.ready")
	ready, readyStamp, err := readScopedExecutionDocument(readyPath)
	if err != nil || string(ready) != enrolled.partitionHash {
		return errors.New("Scoped Execution Partition Publication Requires Recovery")
	}
	if a.scope == "relaunched/"+manifest.MovedChannel {
		actual, err := controllerStoragePath("runtime", a.runtime)
		if err != nil || a.layout != manifest.MovedLayout || actual.VolumeSerial+":"+actual.FileID != manifest.MovedNativeID {
			return errors.New("Scoped Execution Runtime Does Not Match Its Partition")
		}
		a.service = manifest.MovedService
	}
	a.metadata[path], a.metadata[readyPath] = stamp, readyStamp
	return nil
}

const executionSuffix = ".exe"
const executionLauncher = "restudio.rebase.process.ManagedProcessWindowsLauncherMain"

func init() {
	controllerExecutionHostCommand = func(args []string) error {
		if handled, err := controllerSSHExecutionCommand(args); handled {
			return err
		}
		if len(args) == 1 && args[0] == "--capability" {
			fmt.Println("restudio-controller-execution-host/1")
			return nil
		}
		if len(args) != 2 || args[0] != "--scope" {
			return errors.New("Windows Execution Host Requires A Controller Scope")
		}
		return runScopedExecutionHost(args[1])
	}
}

func controllerSSHExecutionImage(identity controllerProcessIdentity) bool {
	storage, err := controllerStoragePath("java", identity.Executable)
	return err == nil && storage.VolumeSerial+":"+storage.FileID == identity.ExecutableIdentity
}

func startControllerSSHExecution(root, bootstrap string) error {
	return runControllerSSHExecution(true)
}

func (authority *scopedExecutionAuthority) seal(account *controllerAccountIdentity) error {
	path := filepath.Join(account.AnchorDirectory, "anchor.json")
	stamp, err := controllerFileIdentity(path)
	if err != nil {
		return err
	}
	record, err := controllerWindowsReadAnchor(account)
	if err != nil {
		return err
	}
	if record == nil || !record.scoped || record.State != "READY" {
		return errors.New("Windows Execution Host Requires A Sealed Scoped Enrollment")
	}
	layout := filepath.Join(account.LocatorDirectory, "layout.json")
	raw, layoutStamp, err := scopedExecutionEnrollment(account, layout)
	if err != nil || layoutStamp != authority.metadata[layout] || controllerBytesDigest(raw) != record.LayoutSHA256 || record.LayoutSHA256 != authority.enrollmentHash {
		return errors.New("Original Scoped Enrollment Does Not Match The Windows Anchor")
	}
	if err := requireScopedExecutionStamp(path, stamp); err != nil {
		return err
	}
	authority.metadata[path] = stamp
	return nil
}

func lockScopedHost(path string) (func(), error) { return controllerWindowsGateWait(path, true, false) }

func scopedPrivatePath(path string, directory bool) error {
	proof, err := controllerWindowsObject(path, directory, false)
	if err != nil {
		return err
	}
	defer proof.close()
	return controllerWindowsPrivateAccess(proof.handle(), controllerCurrentAccountID(), directory, false)
}

func (a *scopedExecutionAuthority) validStorage(s *scopedExecutionSelection) bool {
	var recorded []controllerStorageIdentity
	decoder := json.NewDecoder(bytes.NewReader(s.Storage))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&recorded) != nil || len(recorded) != 5 {
		return false
	}
	roles := []string{"install", "runtime", "java", "release", "userData"}
	paths := []string{a.install, a.runtime, s.Java, filepath.Dir(s.Artifact), a.data}
	for i, role := range roles {
		expected := recorded[i]
		if expected.Role != role || expected.Path != paths[i] {
			return false
		}
		actual, err := controllerStoragePath(role, paths[i])
		if err != nil || !strings.EqualFold(actual.MountPath, expected.MountPath) || !strings.EqualFold(actual.VolumeGUID, expected.VolumeGUID) || !strings.EqualFold(actual.VolumeNT, expected.VolumeNT) || actual.VolumeSerial != expected.VolumeSerial || actual.FileID != expected.FileID || !strings.EqualFold(actual.FileSystem, expected.FileSystem) {
			return false
		}
		if role == "java" {
			s.imageID = actual.VolumeSerial + ":" + actual.FileID
		}
	}
	return true
}

func (s *scopedExecutionSelection) matchesImage(id string) bool {
	return s.imageID != "" && id == s.imageID
}

func executionEnvironment(java, runtimeDir string) ([]string, error) {
	return controllerHostEnvironment(java)
}

func detachExecutionHost() error { return nil }

func (a *scopedExecutionAuthority) pinRequests() error {
	path := filepath.Join(a.runtime, "execution")
	proof, err := controllerWindowsObject(path, true, false)
	if err != nil {
		return err
	}
	if err = controllerWindowsPrivateAccess(proof.handle(), a.account, true, false); err != nil {
		proof.close()
		return err
	}
	a.requests, err = os.Open(path)
	if err != nil {
		proof.close()
		return err
	}
	a.closeRequests = func() { a.requests.Close(); proof.close() }
	if a.adopted {
		install, err := controllerWindowsObject(a.install, true, false)
		if err != nil {
			a.closeRequests()
			return err
		}
		data, err := controllerWindowsObject(a.data, true, false)
		if err != nil {
			install.close()
			a.closeRequests()
			return err
		}
		a.closeRequests = func() { a.requests.Close(); proof.close(); install.close(); data.close() }
	}
	if err = a.requestsCurrent(); err != nil {
		a.closeRequests()
	}
	return err
}

func (a *scopedExecutionAuthority) requestsCurrent() error {
	held, err := a.requests.Stat()
	if err != nil {
		return err
	}
	named, err := os.Lstat(a.requests.Name())
	if err != nil || !named.IsDir() || !os.SameFile(held, named) {
		return errors.New("Original Windows Execution Guard Directory Changed")
	}
	return nil
}

func executionControllerArgs(pid int) ([]string, error) {
	h, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION, false, uint32(pid))
	if err != nil {
		return nil, err
	}
	defer windows.CloseHandle(h)
	line, err := controllerWindowsCommandLine(h)
	if err != nil {
		return nil, err
	}
	return windows.DecomposeCommandLine(line)
}

func (a *scopedExecutionAuthority) openLock(pid int) (*scopedExecutionGrant, error) {
	path := filepath.Join(a.runtime, "service.lock")
	proof, err := controllerWindowsObject(path, false, false)
	if err != nil {
		return nil, err
	}
	defer proof.close()
	if err := controllerWindowsStorageAccess(proof.handle(), a.account, false, false, true); err != nil {
		return nil, err
	}
	stamp, err := controllerFileIdentity(path)
	if err != nil {
		return nil, err
	}
	file, err := os.OpenFile(path, os.O_RDWR, 0)
	if err != nil {
		return nil, err
	}
	storage, err := controllerWindowsVolumePath(proof.handle(), path)
	if err != nil {
		file.Close()
		return nil, err
	}
	grant := &scopedExecutionGrant{authority: a, pid: pid, lock: file, lockStamp: stamp, lockKey: "windows:" + storage.VolumeSerial + ":" + storage.FileID + ":", lockBirth: time.Unix(0, proof.information.CreationTime.Nanoseconds())}
	if err := grant.lockCurrent(pid); err != nil {
		file.Close()
		return nil, err
	}
	return grant, nil
}

var executionQueryFile = windows.NewLazySystemDLL("ntdll.dll").NewProc("NtQueryInformationFile")

func (grant *scopedExecutionGrant) lockCurrent(pid int) error {
	stamp, err := controllerFileIdentity(grant.lock.Name())
	if err != nil || stamp != grant.lockStamp || pid != grant.pid {
		return errors.New("Scoped Execution Service Lock Identity Changed")
	}
	h := windows.Handle(grant.lock.Fd())
	var region windows.Overlapped
	err = windows.LockFileEx(h, windows.LOCKFILE_EXCLUSIVE_LOCK|windows.LOCKFILE_FAIL_IMMEDIATELY, 0, 1, 0, &region)
	if err == nil {
		windows.UnlockFileEx(h, 0, 1, 0, &region)
		return errors.New("Scoped Execution Service Lock Is Unowned")
	}
	if !errors.Is(err, windows.ERROR_LOCK_VIOLATION) {
		return err
	}
	var data struct {
		Count uint32
		PIDs  [128]uintptr
	}
	var ioStatus struct{ Status, Information uintptr }
	status, _, _ := executionQueryFile.Call(uintptr(h), uintptr(unsafe.Pointer(&ioStatus)), uintptr(unsafe.Pointer(&data)), unsafe.Sizeof(data), 47)
	if status != 0 || data.Count > uint32(len(data.PIDs)) || !slices.Contains(data.PIDs[:data.Count], uintptr(pid)) {
		return fmt.Errorf("Scoped Execution Peer Does Not Hold The Original Windows Service Lock (%x)", status)
	}
	return nil
}
