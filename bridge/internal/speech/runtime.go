// Package speech resolves the bundled worker and the local Python environment.
package speech

import (
	"encoding/json"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
)

func Command(args ...string) (*exec.Cmd, error) {
	exe, err := os.Executable()
	if err != nil {
		return nil, err
	}
	root := filepath.Join(filepath.Dir(exe), "speech")
	home, err := os.UserHomeDir()
	if err != nil {
		return nil, err
	}
	data, err := os.ReadFile(filepath.Join(home, ".config/agterm-voice/menu.json"))
	if err != nil {
		return nil, err
	}
	var config struct {
		Python string `json:"python"`
	}
	if json.Unmarshal(data, &config) != nil {
		return nil, errors.New("invalid speech configuration")
	}
	if config.Python == "" {
		config.Python = "/opt/homebrew/bin/python3"
	}
	cmd := exec.Command(config.Python, append([]string{"-B", "-u"}, args...)...)
	cmd.Dir = root
	cmd.Env = append(os.Environ(), "PATH="+home+"/.local/bin:/opt/homebrew/bin:/usr/local/bin:/Applications/agterm.app/Contents/MacOS:/usr/bin:/bin:/usr/sbin:/sbin")
	return cmd, nil
}
