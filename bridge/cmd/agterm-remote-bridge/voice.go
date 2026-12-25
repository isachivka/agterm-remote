package main

import (
	"os"
	"syscall"

	"github.com/isachivka/agterm-remote/bridge/internal/speech"
)

// Local menu commands only. No network verb can turn on the Mac microphone.
func localVoice(args []string) error {
	argv := []string{"talk.py", "listen"}
	if args[0] == "voice-catalog" {
		argv = []string{"-m", "voice.agterm"}
	}
	cmd, err := speech.Command(append(argv, args[1:]...)...)
	if err != nil {
		return err
	}
	if err = os.Chdir(cmd.Dir); err != nil {
		return err
	}
	return syscall.Exec(cmd.Path, cmd.Args, cmd.Env)
}
