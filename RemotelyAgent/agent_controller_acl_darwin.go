package main

import (
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"strings"
	"sync"
	"time"

	"golang.org/x/sys/unix"
)

var controllerACLProofs sync.Map

func controllerPrivateGroupDirectory(_ int, _ string, _ unix.Stat_t) bool { return false }

func controllerFileACL(fd int) error { return controllerCheckACL(fd,false) }
func controllerPrivateACL(fd int) error { return controllerCheckACL(fd,true) }

func controllerClearNewACL(path string) error {
	_, err := runControllerHostCommand("/bin/chmod","-N",path)
	return err
}

func controllerACLStamp(fd int, secret bool) (string,error) {
	var value unix.Stat_t
	if err := unix.Fstat(fd,&value); err != nil { return "",err }
	return fmt.Sprintf("%d:%d:%d:%d:%d:%d:%t",value.Dev,value.Ino,value.Ctim.Sec,value.Ctim.Nsec,value.Mode,value.Uid,secret),nil
}

func controllerCheckACL(fd int, secret bool) error {
	stamp, err := controllerACLStamp(fd,secret)
	if err != nil { return err }
	if _, found := controllerACLProofs.Load(stamp); found { return nil }
	duplicate, err := unix.Dup(fd)
	if err != nil { return err }
	file := os.NewFile(uintptr(duplicate),"controller-acl")
	defer file.Close()
	ctx, cancel := context.WithTimeout(context.Background(),5*time.Second)
	defer cancel()
	command := exec.CommandContext(ctx,"/bin/ls","-dlenL","/dev/fd/3")
	command.ExtraFiles = []*os.File{file}
	var output controllerOutput
	command.Stdout = &output
	command.Stderr = &output
	if err := command.Run(); err != nil { return errors.New("Controller Storage ACL Could Not Be Proven") }
	lines := strings.Split(strings.TrimSpace(output.String()),"\n")
	if len(lines) == 0 { return errors.New("Controller Storage ACL Is Invalid") }
	fields := strings.Fields(lines[0])
	if len(fields) == 0 { return errors.New("Controller Storage ACL Is Invalid") }
	if strings.Contains(fields[0],"+") && len(lines) == 1 { return errors.New("Controller Storage ACL Is Unconfirmed") }
	for _, line := range lines[1:] {
		line = strings.TrimSpace(line)
		colon := strings.IndexByte(line,':')
		if colon < 1 || strings.Trim(line[:colon],"0123456789") != "" { return errors.New("Controller Storage ACL Is Invalid") }
		if strings.Contains(line," deny ") { continue }
		_, permissions, found := strings.Cut(line," allow ")
		if !found { return errors.New("Controller Storage ACL Is Unconfirmed") }
		if secret { return errors.New("Controller Private Storage Contains An Allow ACL") }
		for _, permission := range strings.Split(permissions,",") {
			switch strings.TrimSpace(permission) {
			case "read","readattr","readextattr","readsecurity","list","search","execute","inherited","file_inherit","directory_inherit","limit_inherit","only_inherit":
			default: return errors.New("Controller Storage ACL Permits Unproven Mutation")
			}
		}
	}
	after, err := controllerACLStamp(fd,secret)
	if err != nil { return err }
	if after != stamp { return errors.New("Controller Storage ACL Changed During Admission") }
	controllerACLProofs.Store(stamp,true)
	return nil
}
