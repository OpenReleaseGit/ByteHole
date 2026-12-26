package main

import (
	"archive/zip"
	"bytes"
	"fmt"
	"io"
	"os"
	"path/filepath"
)

// payloadSize is how much room the program takes once unpacked.
func payloadSize() (total uint64) {
	if reader, err := zip.NewReader(bytes.NewReader(payload), int64(len(payload))); err == nil {
		for _, entry := range reader.File {
			total += entry.UncompressedSize64
		}
	}
	return total
}

// extract unpacks an archive into a folder and reports how far along it is, from 0 to 1.
func extract(archive []byte, into string, progress func(float64)) error {
	reader, err := zip.NewReader(bytes.NewReader(archive), int64(len(archive)))
	if err != nil {
		return err
	}
	var total, done uint64
	for _, entry := range reader.File {
		total += entry.UncompressedSize64
	}
	for _, entry := range reader.File {
		if entry.FileInfo().IsDir() {
			continue
		}
		if !filepath.IsLocal(entry.Name) {
			return fmt.Errorf("unexpected path %q", entry.Name)
		}
		path := filepath.Join(into, entry.Name)
		if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
			return err
		}
		if err := writeEntry(entry, path); err != nil {
			return err
		}
		done += entry.UncompressedSize64
		progress(float64(done) / float64(total))
	}
	return nil
}

func writeEntry(entry *zip.File, path string) error {
	in, err := entry.Open()
	if err != nil {
		return err
	}
	defer in.Close()
	return writeFile(path, in)
}

func writeFile(path string, from io.Reader) error {
	out, err := os.Create(path)
	if err != nil {
		return err
	}
	if _, err := io.Copy(out, from); err != nil {
		out.Close()
		return err
	}
	return out.Close()
}

func copyFile(from, to string) error {
	in, err := os.Open(from)
	if err != nil {
		return err
	}
	defer in.Close()
	return writeFile(to, in)
}

func isDir(path string) bool {
	info, err := os.Stat(path)
	return err == nil && info.IsDir()
}

func isFile(path string) bool {
	info, err := os.Stat(path)
	return err == nil && info.Mode().IsRegular()
}
