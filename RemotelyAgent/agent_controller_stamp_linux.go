package main

import (
	"fmt"
	"errors"
	"golang.org/x/sys/unix"
)

func controllerFileIdentity(path string) (string,error) {
	var info unix.Stat_t
	if err := unix.Lstat(path,&info); err != nil { return "",err }
	if uint32(info.Mode)&unix.S_IFMT != unix.S_IFREG || info.Nlink != 1 { return "",errors.New("Controller Runtime File Type Changed") }
	return fmt.Sprintf("%d:%d:%d:%d:%d:%d:%d",info.Dev,info.Ino,info.Size,info.Mtim.Sec,info.Mtim.Nsec,info.Ctim.Sec,info.Ctim.Nsec),nil
}
