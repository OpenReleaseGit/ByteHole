package main

import (
	"archive/zip"
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"io"
	"os"
	"path/filepath"
)

// unpack extracts an archive once into a folder named after its contents and returns that folder.
func unpack(base, name string, archive []byte) (string, error) {
	sum := sha256.Sum256(archive)
	target := filepath.Join(base, name+"-"+hex.EncodeToString(sum[:6]))
	if isDir(target) {
		return target, nil
	}
	if err := os.MkdirAll(base, 0o755); err != nil {
		return "", err
	}
	// Extract beside the target and rename, so an interrupted first run never looks finished.
	temp, err := os.MkdirTemp(base, "unpacking-")
	if err != nil {
		return "", err
	}
	defer os.RemoveAll(temp)
	if err := extract(archive, temp); err != nil {
		return "", fmt.Errorf("unpacking %s: %w", name, err)
	}
	if err := os.Rename(temp, target); err != nil && !isDir(target) {
		return "", err
	}
	removeOld(base, name, target)
	return target, nil
}

func extract(archive []byte, into string) error {
	reader, err := zip.NewReader(bytes.NewReader(archive), int64(len(archive)))
	if err != nil {
		return err
	}
	for _, entry := range reader.File {
		if !filepath.IsLocal(entry.Name) {
			return fmt.Errorf("unexpected path %q", entry.Name)
		}
		path := filepath.Join(into, entry.Name)
		if entry.FileInfo().IsDir() {
			continue
		}
		if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
			return err
		}
		if err := writeEntry(entry, path); err != nil {
			return err
		}
	}
	return nil
}

func writeEntry(entry *zip.File, path string) error {
	in, err := entry.Open()
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.Create(path)
	if err != nil {
		return err
	}
	if _, err := io.Copy(out, in); err != nil {
		out.Close()
		return err
	}
	return out.Close()
}

// removeOld clears earlier versions. A version that is still running keeps its files locked and is left alone.
func removeOld(base, name, keep string) {
	old, _ := filepath.Glob(filepath.Join(base, name+"-*"))
	for _, dir := range old {
		if dir != keep {
			os.RemoveAll(dir)
		}
	}
}

func isDir(path string) bool {
	info, err := os.Stat(path)
	return err == nil && info.IsDir()
}
