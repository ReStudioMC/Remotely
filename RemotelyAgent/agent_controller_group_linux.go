package main

import (
	"io"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"

	"golang.org/x/sys/unix"
)

const controllerGroupDatabaseLimit = 4 * 1024 * 1024

var controllerGroupDatabases = []string{"/etc/nsswitch.conf", "/etc/passwd", "/etc/group"}
var controllerUserDB = []string{"/etc/userdb", "/run/userdb", "/run/host/userdb", "/usr/local/lib/userdb", "/usr/lib/userdb", "/run/systemd/userdb"}

type controllerGroupStamp struct {
	device, inode uint64
	mode          uint32
	changed       unix.Timespec
}

type controllerGroupReceipt struct {
	uid, gid          uint32
	inputs, providers []controllerGroupStamp
	systemd           bool
	home              string
}

var controllerGroupCache struct {
	sync.Mutex
	receipt controllerGroupReceipt
}

func controllerPrivateGroupDirectory(fd int, path string, info unix.Stat_t) bool {
	uid, gid := uint32(os.Geteuid()), uint32(os.Getegid())
	if path == "" || uid == 0 || gid == 0 || uid != uint32(os.Getuid()) || gid != uint32(os.Getgid()) ||
		info.Uid != uid || info.Gid != gid || info.Mode&unix.S_ISGID != 0 {
		return false
	}
	for _, name := range []string{"system.posix_acl_access", "system.posix_acl_default"} {
		if _, err := unix.Fgetxattr(fd, name, nil); err != unix.ENODATA && err != unix.ENOTSUP {
			return false
		}
	}
	home := controllerPrivateGroupHome(uid, gid)
	return home != "" && (path == home || strings.HasPrefix(home, path+"/"))
}

func controllerPrivateGroupHome(uid, gid uint32) string {
	controllerGroupCache.Lock()
	defer controllerGroupCache.Unlock()
	inputs := controllerGroupSnapshot(controllerGroupDatabases, false)
	if inputs == nil {
		return ""
	}
	previous := controllerGroupCache.receipt
	if previous.uid == uid && previous.gid == gid && slices.Equal(inputs, previous.inputs) &&
		(!previous.systemd || slices.Equal(controllerGroupSnapshot(controllerUserDB, true), previous.providers)) {
		return previous.home
	}
	nss, ok := controllerGroupRead(controllerGroupDatabases[0])
	if !ok {
		return ""
	}
	systemd, supported := controllerGroupNSS(nss)
	if !supported {
		return ""
	}
	var providers []controllerGroupStamp
	home := ""
	if systemd {
		providers = controllerGroupSnapshot(controllerUserDB, true)
		if providers == nil {
			return ""
		}
	}
	if !systemd || (uid == gid && gid >= 1000 && gid < 61184 && controllerLocalUserDB()) {
		passwd, passwdOK := controllerGroupRead(controllerGroupDatabases[1])
		groups, groupOK := controllerGroupRead(controllerGroupDatabases[2])
		if !passwdOK || !groupOK {
			return ""
		}
		home = controllerGroupMember(passwd, groups, uid, gid)
	}
	if !slices.Equal(inputs, controllerGroupSnapshot(controllerGroupDatabases, false)) ||
		systemd && !slices.Equal(providers, controllerGroupSnapshot(controllerUserDB, true)) {
		return ""
	}
	controllerGroupCache.receipt = controllerGroupReceipt{uid, gid, inputs, providers, systemd, home}
	return home
}

func controllerGroupNSS(raw string) (bool, bool) {
	seen := map[string]bool{}
	systemd := false
	for _, line := range strings.Split(raw, "\n") {
		line, _, _ = strings.Cut(line, "#")
		key, value, found := strings.Cut(line, ":")
		key = strings.TrimSpace(key)
		if key != "passwd" && key != "group" && key != "initgroups" {
			continue
		}
		if !found || seen[key] {
			return false, false
		}
		seen[key] = true
		switch strings.Join(strings.Fields(value), " ") {
		case "files":
		case "files systemd":
			systemd = true
		default:
			return false, false
		}
	}
	return systemd, seen["passwd"] && seen["group"]
}

func controllerGroupMember(passwd, groups string, uid, gid uint32) string {
	name, home := "", ""
	names := map[string]int{}
	for _, line := range strings.Split(passwd, "\n") {
		if strings.TrimSpace(line) == "" || strings.HasPrefix(line, "#") {
			continue
		}
		fields := strings.Split(line, ":")
		if len(fields) != 7 || strings.TrimSpace(fields[0]) == "" {
			return ""
		}
		userID, userErr := strconv.ParseUint(fields[2], 10, 32)
		groupID, groupErr := strconv.ParseUint(fields[3], 10, 32)
		if userErr != nil || groupErr != nil {
			return ""
		}
		names[fields[0]]++
		if uint32(userID) == uid && uint32(groupID) == gid && name == "" {
			name, home = fields[0], fields[5]
		} else if uint32(userID) == uid || uint32(groupID) == gid {
			return ""
		}
	}
	if name == "" || names[name] != 1 || home == "/" || !filepath.IsAbs(home) || filepath.Clean(home) != home {
		return ""
	}
	found := false
	for _, line := range strings.Split(groups, "\n") {
		if strings.TrimSpace(line) == "" || strings.HasPrefix(line, "#") {
			continue
		}
		fields := strings.Split(line, ":")
		if len(fields) != 4 || strings.TrimSpace(fields[0]) == "" {
			return ""
		}
		groupID, err := strconv.ParseUint(fields[2], 10, 32)
		if err != nil {
			return ""
		}
		if uint32(groupID) != gid && fields[0] != name {
			continue
		}
		if found || uint32(groupID) != gid || fields[0] != name {
			return ""
		}
		for _, member := range strings.Split(fields[3], ",") {
			if member != "" && member != name {
				return ""
			}
		}
		found = true
	}
	if !found {
		return ""
	}
	return home
}

func controllerGroupRead(path string) (string, bool) {
	fd, err := unix.Open(path, unix.O_RDONLY|unix.O_NOFOLLOW|unix.O_CLOEXEC, 0)
	if err != nil {
		return "", false
	}
	file := os.NewFile(uintptr(fd), path)
	defer file.Close()
	data, err := io.ReadAll(io.LimitReader(file, controllerGroupDatabaseLimit+1))
	return string(data), err == nil && len(data) <= controllerGroupDatabaseLimit
}

func controllerLocalUserDB() bool {
	for _, path := range controllerUserDB {
		entries, err := os.ReadDir(path)
		if os.IsNotExist(err) {
			continue
		}
		if err != nil {
			return false
		}
		for _, entry := range entries {
			if path != "/run/systemd/userdb" || entry.Name() != "io.systemd.DynamicUser" {
				return false
			}
			if _, ok := controllerGroupStat(filepath.Join(path, entry.Name()), unix.S_IFSOCK, false); !ok {
				return false
			}
		}
	}
	return true
}

func controllerGroupSnapshot(paths []string, directories bool) []controllerGroupStamp {
	result := make([]controllerGroupStamp, 0, len(paths)*3)
	seen := map[string]bool{}
	for _, path := range paths {
		mode := uint32(unix.S_IFREG)
		if directories {
			mode = unix.S_IFDIR
		}
		for name := path; !seen[name]; name = filepath.Dir(name) {
			stamp, ok := controllerGroupStat(name, mode, directories)
			if !ok {
				return nil
			}
			result = append(result, stamp)
			seen[name] = true
			mode = unix.S_IFDIR
		}
	}
	return result
}

func controllerGroupStat(path string, kind uint32, optional bool) (controllerGroupStamp, bool) {
	var info unix.Stat_t
	if err := unix.Lstat(path, &info); err != nil {
		return controllerGroupStamp{}, optional && err == unix.ENOENT
	}
	if info.Mode&unix.S_IFMT != kind || info.Uid != 0 || kind != unix.S_IFSOCK && info.Mode&0022 != 0 ||
		kind == unix.S_IFREG && info.Nlink != 1 {
		return controllerGroupStamp{}, false
	}
	return controllerGroupStamp{uint64(info.Dev), uint64(info.Ino), info.Mode, info.Ctim}, true
}
