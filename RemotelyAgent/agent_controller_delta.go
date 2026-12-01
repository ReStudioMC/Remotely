//go:build linux || darwin || windows

package main

import (
	"bytes"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"time"
)

func fetchControllerDelta(ctx context.Context, root string, client *http.Client, deltas []controllerDelta, target controllerDownload, output io.Writer) bool {
	if len(deltas) == 0 {
		return false
	}
	ctx, cancel := context.WithTimeout(ctx, 12*time.Second)
	defer cancel()
	base, delta := findControllerDeltaBase(ctx, root, deltas)
	if base == nil {
		return false
	}
	defer base.Close()
	var patch bytes.Buffer
	if err := downloadControllerAsset(ctx, client, delta.controllerDownload, &patch); err != nil {
		return false
	}
	return applyControllerDelta(ctx, base, delta.BaseBytes, patch.Bytes(), target, output) == nil
}

func findControllerDeltaBase(ctx context.Context, root string, deltas []controllerDelta) (*os.File, controllerDelta) {
	releases := filepath.Join(root, "releases")
	visited := make(map[string]bool)
	open := func(digest string) (*os.File, controllerDelta) {
		if !controllerDigest(digest) || visited[digest] || ctx.Err() != nil {
			return nil, controllerDelta{}
		}
		visited[digest] = true
		release := filepath.Join(releases, digest)
		if err := controllerPrivateRoot(release); err != nil {
			return nil, controllerDelta{}
		}
		manifest, _, err := readControllerManifest(filepath.Join(release, "manifest.json"), digest)
		if err != nil || manifest.Payload.Format != "jar" {
			return nil, controllerDelta{}
		}
		for _, delta := range deltas {
			if delta.BaseSHA256 == manifest.Payload.SHA256 && delta.BaseBytes == manifest.Payload.Bytes {
				if base := openControllerDeltaBase(ctx, filepath.Join(release, "controller.jar"), delta); base != nil {
					return base, delta
				}
			}
		}
		return nil, controllerDelta{}
	}
	if selected, err := readControllerSelection(root); err == nil && selected != nil {
		for _, digest := range []string{selected.ManifestSHA256, selected.Previous} {
			if base, delta := open(digest); base != nil {
				return base, delta
			}
		}
	}
	directory, err := os.Open(releases)
	if err != nil {
		return nil, controllerDelta{}
	}
	defer directory.Close()
	entries, _ := directory.ReadDir(64)
	for _, entry := range entries {
		if entry.IsDir() {
			if base, delta := open(entry.Name()); base != nil {
				return base, delta
			}
		}
	}
	return nil, controllerDelta{}
}

func openControllerDeltaBase(ctx context.Context, path string, delta controllerDelta) *os.File {
	if err := controllerPayloadMode(path, false, false); err != nil {
		return nil
	}
	before, err := os.Lstat(path)
	if err != nil || !before.Mode().IsRegular() || before.Size() != delta.BaseBytes {
		return nil
	}
	base, err := os.Open(path)
	if err != nil {
		return nil
	}
	if verifyControllerDeltaBase(ctx, base, before, delta) {
		return base
	}
	_ = base.Close()
	return nil
}

func verifyControllerDeltaBase(ctx context.Context, base *os.File, before os.FileInfo, delta controllerDelta) bool {
	opened, err := base.Stat()
	if err != nil || !os.SameFile(before, opened) || opened.Size() != delta.BaseBytes {
		return false
	}
	digest := sha256.New()
	source := io.NewSectionReader(base, 0, delta.BaseBytes)
	if err := copyControllerDelta(ctx, digest, source, delta.BaseBytes, make([]byte, 65536)); err != nil {
		return false
	}
	after, err := base.Stat()
	return err == nil && after.Size() == delta.BaseBytes && before.ModTime().Equal(after.ModTime()) && hex.EncodeToString(digest.Sum(nil)) == delta.BaseSHA256
}

func applyControllerDelta(ctx context.Context, base io.ReaderAt, baseBytes int64, patch []byte, target controllerDownload, output io.Writer) error {
	defer controllerPhase("delivery.delta")()
	reader, err := gzip.NewReader(bytes.NewReader(patch))
	if err != nil {
		return err
	}
	defer reader.Close()
	var header [12]byte
	if _, err := io.ReadFull(reader, header[:]); err != nil || string(header[:8]) != "RSCDJAR1" {
		return errors.New("Controller Delta Format Is Invalid")
	}
	commands := binary.BigEndian.Uint32(header[8:])
	if commands == 0 || commands > 32768 {
		return errors.New("Controller Delta Command Count Is Invalid")
	}
	digest := sha256.New()
	writer := io.MultiWriter(output, digest)
	buffer := make([]byte, 65536)
	remaining := target.Bytes
	for range commands {
		var command [5]byte
		if _, err := io.ReadFull(reader, command[:]); err != nil {
			return err
		}
		length := int64(binary.BigEndian.Uint32(command[1:]))
		if length < 1 || length > remaining {
			return errors.New("Controller Delta Exceeds Its Target Size")
		}
		var source io.Reader = reader
		switch command[0] {
		case 0:
			var raw [4]byte
			if _, err := io.ReadFull(reader, raw[:]); err != nil {
				return err
			}
			offset := int64(binary.BigEndian.Uint32(raw[:]))
			if length > baseBytes-offset {
				return errors.New("Controller Delta Copy Is Outside Its Base")
			}
			source = io.NewSectionReader(base, offset, length)
		case 1:
		default:
			return errors.New("Controller Delta Operation Is Invalid")
		}
		if err := copyControllerDelta(ctx, writer, source, length, buffer); err != nil {
			return err
		}
		remaining -= length
	}
	var trailer [1]byte
	if _, err := io.ReadFull(reader, trailer[:]); err != io.EOF || remaining != 0 || hex.EncodeToString(digest.Sum(nil)) != target.SHA256 {
		return errors.New("Controller Delta Result Does Not Match Its Release")
	}
	return nil
}

func copyControllerDelta(ctx context.Context, output io.Writer, source io.Reader, remaining int64, buffer []byte) error {
	for remaining > 0 {
		if err := ctx.Err(); err != nil {
			return err
		}
		block := buffer[:min(remaining, int64(len(buffer)))]
		if _, err := io.ReadFull(source, block); err != nil {
			return err
		}
		if _, err := output.Write(block); err != nil {
			return err
		}
		remaining -= int64(len(block))
	}
	return nil
}
