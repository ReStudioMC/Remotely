package main

import (
	"fmt"
	"errors"
	"unsafe"
	"golang.org/x/sys/windows"
)

var getFileInformationByHandleExProc = windows.NewLazySystemDLL("kernel32.dll").NewProc("GetFileInformationByHandleEx")

func controllerFileIdentity(path string) (string,error) {
	handle, err := windows.CreateFile(windows.StringToUTF16Ptr(path),windows.FILE_READ_ATTRIBUTES,windows.FILE_SHARE_READ|windows.FILE_SHARE_WRITE|windows.FILE_SHARE_DELETE,nil,windows.OPEN_EXISTING,windows.FILE_FLAG_OPEN_REPARSE_POINT,0)
	if err != nil { return "",err }
	defer windows.CloseHandle(handle)
	var identity windows.ByHandleFileInformation
	if err := windows.GetFileInformationByHandle(handle,&identity); err != nil { return "",err }
	if identity.FileAttributes&(windows.FILE_ATTRIBUTE_REPARSE_POINT|windows.FILE_ATTRIBUTE_DIRECTORY) != 0 || identity.NumberOfLinks != 1 { return "",errors.New("Controller Runtime File Type Changed") }
	var basic struct { Created int64; Accessed int64; Written int64; Changed int64; Attributes uint32; Padding uint32 }
	ok, _, failure := getFileInformationByHandleExProc.Call(uintptr(handle),0,uintptr(unsafe.Pointer(&basic)),unsafe.Sizeof(basic))
	if ok == 0 { return "",failure }
	return fmt.Sprintf("%d:%d:%d:%d:%d:%d:%d",identity.VolumeSerialNumber,identity.FileIndexHigh,identity.FileIndexLow,identity.FileSizeHigh,identity.FileSizeLow,basic.Written,basic.Changed),nil
}
