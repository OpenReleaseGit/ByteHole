package main

import (
	"os"
	"path/filepath"
	"syscall"

	"golang.org/x/sys/windows"
)

// What the installer's own folder picker shows.

type drive struct {
	Path string `json:"path"`
	Free uint64 `json:"free"`
}

type listing struct {
	Path    string   `json:"path"`
	Parent  string   `json:"parent"` // "" at the top of a drive
	Folders []string `json:"folders"`
	Drives  []drive  `json:"drives"`
	Closed  bool     `json:"closed"` // Windows doesn't let this user look inside
}

// browse lists the folders in a folder, or in the nearest one above it that exists.
func browse(path string) listing {
	path = filepath.Clean(path)
	for !isDir(path) && path != filepath.Dir(path) {
		path = filepath.Dir(path)
	}
	found := listing{Path: path, Folders: []string{}, Drives: drives()}
	if parent := filepath.Dir(path); parent != path {
		found.Parent = parent
	}
	entries, err := os.ReadDir(path)
	found.Closed = err != nil
	for _, entry := range entries {
		info, err := entry.Info()
		if err != nil || !entry.IsDir() {
			continue
		}
		const unseen = windows.FILE_ATTRIBUTE_HIDDEN | windows.FILE_ATTRIBUTE_SYSTEM
		if data, ok := info.Sys().(*syscall.Win32FileAttributeData); ok && data.FileAttributes&unseen != 0 {
			continue
		}
		found.Folders = append(found.Folders, entry.Name())
	}
	return found
}

// drives lists the ones a program can be installed on.
func drives() (found []drive) {
	present, _ := windows.GetLogicalDrives()
	for i := range 26 {
		if present&(1<<i) == 0 {
			continue
		}
		path := string(rune('A'+i)) + `:\`
		name, _ := syscall.UTF16PtrFromString(path)
		kind := windows.GetDriveType(name)
		one := drive{Path: path}
		if (kind == windows.DRIVE_FIXED || kind == windows.DRIVE_REMOVABLE) && windows.GetDiskFreeSpaceEx(name, &one.Free, nil, nil) == nil {
			found = append(found, one)
		}
	}
	return found
}
