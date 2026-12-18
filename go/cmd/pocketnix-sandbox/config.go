package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strings"
)

// configPath is what nix/sandbox.nix writes, field for field `config`.
const configPath = "/etc/pocketnix/sandbox.json"

const defaultProfile = "default"

type config struct {
	Bwrap    string             `json:"bwrap"`
	Git      string             `json:"git"`
	Less     string             `json:"less"`
	Profiles map[string]profile `json:"profiles"`
}

// profile is one of `pocketnix.guest.sandbox.profiles`, whose descriptions say what each field does.
type profile struct {
	Network struct {
		AllowedHosts []string `json:"allowedHosts"`
	} `json:"network"`
	Environment struct {
		Set       map[string]string `json:"set"`
		Pass      []string          `json:"pass"`
		FromFiles map[string]string `json:"fromFiles"`
	} `json:"environment"`
	Home struct {
		Copy     []string `json:"copy"`
		ReadOnly []string `json:"readOnly"`
		Writable []string `json:"writable"`
	} `json:"home"`
}

func optionName(profile, rest string) string {
	return "pocketnix.guest.sandbox.profiles." + profile + "." + rest
}

func loadConfig(path string) (config, error) {
	var c config
	f, err := os.Open(path)
	if errors.Is(err, fs.ErrNotExist) {
		return c, fmt.Errorf("%s isn't there: turn pocketnix.guest.sandbox.enable on", path)
	}
	if err != nil {
		return c, err
	}
	defer f.Close()
	d := json.NewDecoder(f)
	d.DisallowUnknownFields()
	if err := d.Decode(&c); err != nil {
		return c, fmt.Errorf("%s: %w", path, err)
	}
	return c, nil
}

func (c config) profile(name string) (profile, error) {
	p, ok := c.Profiles[name]
	if !ok {
		names := make([]string, 0, len(c.Profiles))
		for n := range c.Profiles {
			names = append(names, n)
		}
		slices.Sort(names)
		return p, fmt.Errorf("no profile %q in pocketnix.guest.sandbox.profiles; there are: %s", name, strings.Join(names, " "))
	}
	return p, nil
}

// homePath is a `home.*` option's path under home. Such an option names things inside the home,
// never the home itself.
func homePath(home, option, p string) (string, error) {
	if !filepath.IsLocal(p) || filepath.Clean(p) == "." {
		return "", fmt.Errorf("%s: %q isn't a path below the home", option, p)
	}
	return filepath.Join(home, p), nil
}
