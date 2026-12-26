package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"regexp"
	"sync"
)

// Store keeps JSON files in one folder. Each write goes to a temporary file
// first, so a crash cannot leave a half-written file.
type Store struct {
	Dir string
	mu  sync.Mutex
}

var safeName = regexp.MustCompile(`^[A-Za-z0-9-]{1,64}$`)

func (s *Store) Read(name string, out any) error {
	b, err := os.ReadFile(filepath.Join(s.Dir, name))
	if err != nil {
		return err
	}
	return json.Unmarshal(b, out)
}

func (s *Store) Write(name string, v any) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	p := filepath.Join(s.Dir, name)
	if err := os.MkdirAll(filepath.Dir(p), 0o700); err != nil {
		return err
	}
	if err := os.WriteFile(p+".tmp", b, 0o600); err != nil {
		return err
	}
	return os.Rename(p+".tmp", p)
}

func (s *Store) Delete(name string) error {
	err := os.Remove(filepath.Join(s.Dir, name))
	if os.IsNotExist(err) {
		return nil
	}
	return err
}

// List returns the names in a folder, without .json.
func (s *Store) List(dir string) []string {
	m, _ := filepath.Glob(filepath.Join(s.Dir, dir, "*.json"))
	out := make([]string, 0, len(m))
	for _, p := range m {
		b := filepath.Base(p)
		out = append(out, b[:len(b)-5])
	}
	return out
}
