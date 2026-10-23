//go:build linux || darwin

package main

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strconv"
	"time"

	"golang.org/x/sys/unix"
)

func controllerAccount() (*controllerAccountIdentity, error) {
	if os.Getuid() != os.Geteuid() {
		return nil, controllerUnavailable("ACCOUNT_IDENTITY", "Controller Requires The Actual Unprivileged Account Identity")
	}
	home, err := controllerAccountHome()
	if err != nil {
		return nil, err
	}
	if !filepath.IsAbs(home) || filepath.Clean(home) != home {
		return nil, errors.New("Controller Account Home Is Not Canonical")
	}
	if err := controllerTrustedAncestors(home); err != nil {
		return nil, err
	}
	parent := filepath.Join(home, ".restudio")
	if err := controllerPrivateDirectory(parent); err != nil {
		return nil, err
	}
	locator := filepath.Join(parent, "controller-owner")
	created := false
	if err := os.Mkdir(locator, 0700); err == nil {
		created = true
		if err := controllerProtectNewPath(locator, true); err != nil {
			return nil, err
		}
	} else if !errors.Is(err, os.ErrExist) {
		return nil, err
	}
	if err := controllerPrivateRoot(locator); err != nil {
		return nil, err
	}
	account := &controllerAccountIdentity{ID: "uid:" + strconv.Itoa(os.Geteuid()), Home: home, LocatorDirectory: locator, NewGate: created}
	if created {
		unlock, err := controllerAccountLock(account)
		if err != nil {
			return nil, err
		}
		unlock()
		account.NewGate = false
	} else if err := controllerSecretPath(filepath.Join(locator, "account.gate")); err != nil {
		return nil, errors.New("Controller Account Gate Is Missing Or Unsafe. Preserve Owner Recovery")
	}
	return account, nil
}

func controllerAccountLock(account *controllerAccountIdentity) (func(), error) {
	if err := controllerPrivateRoot(account.LocatorDirectory); err != nil {
		return nil, err
	}
	path := filepath.Join(account.LocatorDirectory, "account.gate")
	flags := unix.O_RDWR | unix.O_NOFOLLOW | unix.O_CLOEXEC
	if account.NewGate {
		flags |= unix.O_CREAT | unix.O_EXCL
	}
	fd, err := unix.Open(path, flags, 0600)
	if err != nil {
		return nil, err
	}
	fail := func(err error) (func(), error) { unix.Close(fd); return nil, err }
	if err := controllerTrustedFD(fd, false); err != nil {
		return fail(err)
	}
	var opened unix.Stat_t
	if err := unix.Fstat(fd, &opened); err != nil {
		return fail(err)
	}
	if uint32(opened.Mode)&0077 != 0 || opened.Uid != uint32(os.Geteuid()) {
		return fail(errors.New("Controller Account Gate Must Be Private And Account Owned"))
	}
	if err := controllerPrivateACL(fd); err != nil {
		return fail(err)
	}
	if account.NewGate {
		if err := unix.Fsync(fd); err != nil {
			return fail(err)
		}
		if err := syncControllerDirectory(account.LocatorDirectory); err != nil {
			return fail(err)
		}
	}
	deadline := time.Now().Add(10 * time.Second)
	lock := unix.Flock_t{Type: unix.F_WRLCK, Whence: 0, Start: 0, Len: 1}
	for {
		err := unix.FcntlFlock(uintptr(fd), unix.F_SETLK, &lock)
		if err == nil {
			break
		}
		if err != unix.EAGAIN && err != unix.EACCES {
			return fail(err)
		}
		if time.Now().After(deadline) {
			return fail(errors.New("Controller Account Is Busy"))
		}
		time.Sleep(20 * time.Millisecond)
	}
	var named unix.Stat_t
	if err := unix.Lstat(path, &named); err != nil {
		return fail(err)
	}
	if named.Dev != opened.Dev || named.Ino != opened.Ino {
		return fail(errors.New("Controller Account Gate Changed"))
	}
	return func() { unix.Close(fd) }, nil
}

func controllerCurrentAccountID() string { return "uid:" + strconv.Itoa(os.Geteuid()) }

func controllerAccountData(account *controllerAccountIdentity) (string, error) {
	if runtime.GOOS == "darwin" {
		return filepath.Join(account.Home, "Library", "Application Support", "ReStudio"), nil
	}
	return filepath.Join(account.Home, ".local", "share", "restudio"), nil
}

func controllerAccountPrepare(account *controllerAccountIdentity) error {
	return resumeControllerAccountLayout(filepath.Join(account.LocatorDirectory, "installation"), account)
}
func controllerAccountVerifyLayout(root string, raw []byte) error                         { return nil }
func controllerAccountPublishLayout(account *controllerAccountIdentity, raw []byte) error { return nil }

func controllerStagingDirectory(account *controllerAccountIdentity) string {
	return filepath.Join(account.Home, ".restudio", "controller-staging")
}
func controllerCreateFile(path string, mode os.FileMode) (*os.File, error) {
	return os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, mode)
}
func controllerCreateTemporary(directory, prefix string) (*os.File, error) {
	return os.CreateTemp(directory, prefix)
}

func controllerLegacyAdmission(account *controllerAccountIdentity, staged, digest string) (string, string, string, error) {
	if staged != "" {
		return "", "", "", errors.New("Staged Legacy Manifests Are Only Supported On Windows")
	}
	root, err := controllerInstallRoot()
	return root, root, filepath.Join(root, "releases", digest, "manifest.json"), err
}
func controllerLegacyEvidence(root string) string { return root }
func writeControllerLegacyJSON(root, name string, value any) error {
	return writeControllerJSON(root, name, value)
}
func controllerLegacyPublishLayout(account *controllerAccountIdentity, layout *controllerAccountLayout, processes []controllerProcessIdentity) error {
	return publishControllerAccountLayout(account, layout, processes)
}

func controllerLegacyRevalidate(account *controllerAccountIdentity) error { return nil }

func controllerAccountResidentLayout(root string) (*controllerAccountLayout, bool, error) {
	return nil, false, nil
}

func controllerPrepareUploadFile(path string) error { return nil }

func controllerOriginalLayout(root string, account *controllerAccountIdentity) (*controllerAccountLayout, []controllerProcessIdentity, error) {
	return controllerCandidateLayout(root, account)
}

func controllerOriginalDiscovery(path string) error { return controllerSecretPath(path) }
func controllerOriginalBrokers(account *controllerAccountIdentity) error {
	return controllerPersistentInventory(account)
}

func controllerOriginalReceipt(account *controllerAccountIdentity, layout *controllerAccountLayout) error {
	return nil
}

func controllerRetireStoppedDiscovery(account *controllerAccountIdentity, root, digest, expected string, expires int64) (any, error) {
	return nil, errors.New("Stopped Discovery Recovery Requires Windows Private Enrollment")
}

func controllerOriginalPorts(discovery *controllerLegacyDiscovery) error { return nil }

func controllerUnstartedBroker(root string, selected *controllerSelection) (bool, error) {
	return false, nil
}

func controllerAdoptStoppedRuntime(root, runtimeDir string) (bool, error) {
	return false, nil
}

func controllerLayoutRootIdentity(path string) (string, error) {
	if err := controllerSecurePath(path, true); err != nil {
		return "", err
	}
	var info unix.Stat_t
	if err := unix.Lstat(path, &info); err != nil {
		return "", err
	}
	if uint32(info.Mode)&unix.S_IFMT != unix.S_IFDIR {
		return "", errors.New("Controller Layout Root Type Changed")
	}
	return fmt.Sprintf("%d:%d", info.Dev, info.Ino), nil
}
