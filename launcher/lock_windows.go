package main

import (
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"unsafe"

	"golang.org/x/sys/windows"
)

// Locking a folder: everything in it gets a mark that makes Windows refuse changes by programs less trusted than the
// download service, which the guard starts. The service runs these commands, so they are as trusted as it is.

const (
	lockLevel = "S-1-16-8448" // medium plus integrity
	lockRID   = 0x2100

	exitNotTrusted = 3 // the guard did not start whoever asked
)

// lockCommand handles --lock and --unlock and reports whether this start was for one of them.
func lockCommand(args []string) bool {
	if len(args) != 2 || args[0] != "--lock" && args[0] != "--unlock" {
		return false
	}
	if integrityLevel() < lockRID {
		os.Exit(exitNotTrusted)
	}
	if err := setLock(args[1], args[0] == "--lock"); err != nil {
		os.Exit(1)
	}
	return true
}

func integrityLevel() uint32 {
	buffer := make([]byte, 256)
	var size uint32
	if windows.GetTokenInformation(windows.GetCurrentProcessToken(), windows.TokenIntegrityLevel, &buffer[0], uint32(len(buffer)), &size) != nil {
		return 0
	}
	sid := (*windows.Tokenmandatorylabel)(unsafe.Pointer(&buffer[0])).Label.Sid
	return sid.SubAuthority(uint32(sid.SubAuthorityCount()) - 1)
}

// setLock puts the mark on a folder and everything in it, or takes it off.
func setLock(folder string, on bool) error {
	file, dir, err := marks(on)
	if err != nil {
		return err
	}
	mark := func(path string, isDir bool) error {
		acl := file
		if isDir {
			acl = dir
		}
		return windows.SetNamedSecurityInfo(path, windows.SE_FILE_OBJECT, windows.LABEL_SECURITY_INFORMATION, nil, nil, nil, acl)
	}
	if err := mark(folder, true); errors.Is(err, windows.ERROR_ACCESS_DENIED) {
		// On a second drive, people often own their folders without the right to mark them.
		user, err := windows.GetCurrentProcessToken().GetTokenUser()
		if err != nil {
			return err
		}
		if err := hiddenCommand("icacls.exe", folder, "/grant", "*"+user.User.Sid.String()+":(OI)(CI)F", "/q").Run(); err != nil {
			return err
		}
		if err := mark(folder, true); err != nil {
			return err
		}
	} else if err != nil {
		return err
	}
	var problems []error
	filepath.WalkDir(folder, func(path string, entry fs.DirEntry, err error) error {
		switch {
		case err != nil:
			problems = append(problems, err)
		case path != folder && entry.Type()&(fs.ModeSymlink|fs.ModeIrregular) == 0: // links lead out of the folder
			if err := mark(path, entry.IsDir()); err != nil && !errors.Is(err, fs.ErrNotExist) {
				problems = append(problems, err)
			}
		}
		return nil
	})
	return errors.Join(problems...)
}

// marks returns the mark for files and the one for folders, which new files in them inherit. Taking the lock off gives
// them the level that Windows assumes for everything without a mark.
func marks(on bool) (file, dir *windows.ACL, err error) {
	level := "ME"
	if on {
		level = lockLevel
	}
	acl := func(inherit string) (*windows.ACL, error) {
		descriptor, err := windows.SecurityDescriptorFromString("S:(ML;" + inherit + ";NW;;;" + level + ")")
		if err != nil {
			return nil, err
		}
		acl, _, err := descriptor.SACL()
		return acl, err
	}
	if file, err = acl(""); err == nil {
		dir, err = acl("OICI")
	}
	return file, dir, err
}

// isLocked reports whether a folder has the mark.
func isLocked(folder string) bool {
	descriptor, err := windows.GetNamedSecurityInfo(folder, windows.SE_FILE_OBJECT, windows.LABEL_SECURITY_INFORMATION)
	if err != nil {
		return false
	}
	text := descriptor.String()
	return strings.Contains(text, lockLevel) || strings.Contains(text, ";MP)")
}
