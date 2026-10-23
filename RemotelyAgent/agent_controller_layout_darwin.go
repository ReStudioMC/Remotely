package main

import "golang.org/x/sys/unix"

func controllerCommitNewFile(source, destination string) error {
	if err := unix.RenameatxNp(unix.AT_FDCWD, source, unix.AT_FDCWD, destination, unix.RENAME_EXCL); err != nil {
		return err
	}
	return nil
}
