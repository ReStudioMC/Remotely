package main

import (
	"archive/zip"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"runtime"
	"sync"
	"unsafe"

	"golang.org/x/sys/windows"
)

type conptyLibrary struct {
	create, resize, close *windows.Proc
	pins                  []*controllerWindowsProof
}

var executionConpty struct {
	sync.Mutex
	classpath string
	requests  string
	current   *conptyLibrary
	libraries map[string]*conptyLibrary
}

func (config executionLauncherConfig) conpty() (*conptyLibrary, error) {
	executionConpty.Lock()
	defer executionConpty.Unlock()
	if executionConpty.current != nil && executionConpty.classpath == config.classpath && executionConpty.requests == config.requests {
		return executionConpty.current, nil
	}
	version := windows.RtlGetVersion()
	var library *conptyLibrary
	var err error
	if version.ProductType != 1 && version.BuildNumber <= 17763 {
		library, err = loadConpty("kernel32.dll")
	} else {
		library, err = config.bundledConpty()
	}
	if err != nil {
		return nil, fmt.Errorf("Load Windows Execution Console: %w", err)
	}
	executionConpty.classpath, executionConpty.requests, executionConpty.current = config.classpath, config.requests, library
	return library, nil
}

func (config executionLauncherConfig) bundledConpty() (*conptyLibrary, error) {
	arch := map[string]string{"amd64": "x86-64", "arm64": "aarch64"}[runtime.GOARCH]
	if arch == "" {
		return nil, fmt.Errorf("Unsupported Windows Console Architecture %s", runtime.GOARCH)
	}
	prefix := "resources/com/pty4j/native/win/" + arch + "/"
	for _, archive := range filepath.SplitList(config.classpath) {
		files, err := conptyResources(archive, prefix, config.current)
		if err != nil {
			return nil, err
		}
		if files == nil {
			continue
		}
		key := controllerBytesDigest([]byte(controllerBytesDigest(files[0]) + controllerBytesDigest(files[1])))
		dir := filepath.Join(config.requests, "conpty-"+key)
		if library := executionConpty.libraries[dir]; library != nil {
			return library, nil
		}
		if _, err := controllerWindowsCreateDirectory(dir, controllerCurrentAccountID()); err != nil {
			return nil, err
		}
		if err := scopedPrivatePath(dir, true); err != nil {
			return nil, err
		}
		var pins []*controllerWindowsProof
		for index, name := range []string{"conpty.dll", "OpenConsole.exe"} {
			pin, err := pinConptyFile(filepath.Join(dir, name), files[index])
			if err != nil {
				for _, prior := range pins {
					prior.close()
				}
				return nil, err
			}
			pins = append(pins, pin)
		}
		library, err := loadConpty(filepath.Join(dir, "conpty.dll"))
		if err != nil {
			for _, pin := range pins {
				pin.close()
			}
			return nil, err
		}
		library.pins = pins
		if executionConpty.libraries == nil {
			executionConpty.libraries = make(map[string]*conptyLibrary)
		}
		executionConpty.libraries[dir] = library
		return library, nil
	}
	return nil, errors.New("The Controller Package Is Missing Its Windows Console")
}

func conptyResources(path, prefix string, current func() error) ([][]byte, error) {
	pin, err := controllerWindowsObjectAccess(path, false, false, true)
	if err != nil {
		return nil, err
	}
	defer pin.close()
	if err := current(); err != nil {
		return nil, err
	}
	reader, err := zip.OpenReader(path)
	if err != nil {
		return nil, err
	}
	defer reader.Close()
	var files [][]byte
	for i, name := range []string{"conpty.dll", "OpenConsole.exe"} {
		entry, err := reader.Open(prefix + name)
		if i == 0 && errors.Is(err, os.ErrNotExist) {
			return nil, nil
		}
		if err != nil {
			return nil, err
		}
		const limit = 16 << 20
		raw, err := io.ReadAll(io.LimitReader(entry, limit+1))
		entry.Close()
		if err != nil {
			return nil, err
		}
		if len(raw) == 0 || len(raw) > limit {
			return nil, errors.New("Windows Console Resource Size Is Invalid")
		}
		files = append(files, raw)
	}
	return files, nil
}

func pinConptyFile(path string, raw []byte) (*controllerWindowsProof, error) {
	pin, err := controllerWindowsObjectAccess(path, false, false, true)
	if errors.Is(err, os.ErrNotExist) {
		err = controllerWindowsWriteBytes(path, raw, false)
		if err != nil && !errors.Is(err, os.ErrExist) {
			return nil, err
		}
		pin, err = controllerWindowsObjectAccess(path, false, false, true)
	}
	if err != nil {
		return nil, err
	}
	if err = verifyControllerFile(path, controllerBytesDigest(raw), int64(len(raw))); err != nil {
		pin.close()
		return nil, err
	}
	return pin, nil
}

func loadConpty(path string) (*conptyLibrary, error) {
	handle, err := windows.LoadLibraryEx(path, 0, windows.LOAD_LIBRARY_SEARCH_SYSTEM32)
	if err != nil {
		return nil, err
	}
	dll := &windows.DLL{Name: path, Handle: handle}
	library := &conptyLibrary{}
	for _, entry := range []struct {
		name   string
		target **windows.Proc
	}{
		{"CreatePseudoConsole", &library.create}, {"ResizePseudoConsole", &library.resize}, {"ClosePseudoConsole", &library.close},
	} {
		*entry.target, err = dll.FindProc(entry.name)
		if err != nil {
			dll.Release()
			return nil, err
		}
	}
	return library, nil
}

func conptyCoord(size windows.Coord) uintptr {
	return uintptr(uint32(uint16(size.X)) | uint32(uint16(size.Y))<<16)
}

func (library *conptyLibrary) open(size windows.Coord, input, output windows.Handle, console *windows.Handle) error {
	result, _, _ := library.create.Call(conptyCoord(size), uintptr(input), uintptr(output), 0, uintptr(unsafe.Pointer(console)))
	if int32(result) < 0 {
		return fmt.Errorf("CreatePseudoConsole HRESULT 0x%x", uint32(result))
	}
	return nil
}

func (library *conptyLibrary) setSize(console windows.Handle, size windows.Coord) error {
	result, _, _ := library.resize.Call(uintptr(console), conptyCoord(size))
	if int32(result) < 0 {
		return fmt.Errorf("ResizePseudoConsole HRESULT 0x%x", uint32(result))
	}
	return nil
}
