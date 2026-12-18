// Command pocketnix-sandbox runs a command on a project inside bubblewrap. The project is an
// overlay: what the command changes reaches the real files only as a patch the user applies.
package main

import (
	"fmt"
	"os"
)

func main() {
	fmt.Fprintln(os.Stderr, "pocketnix-sandbox: no commands yet")
	os.Exit(2)
}
