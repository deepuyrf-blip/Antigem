package handlers

import (
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"time"

	"gemini-server/pkg/config"
)

// Codex account switching.
//
// The live login is ~/.codex/auth.json (written by `codex login`). Saving copies it to
// ~/.codex/accounts/<id>.json; switching copies one back. Nothing here talks to OpenAI:
// it is the same file the CLI itself reads, so a switch is what the next codex run sees.

type codexSavedAccount struct {
	ID      string `json:"id"`
	Email   string `json:"email,omitempty"`
	Plan    string `json:"plan,omitempty"`
	SavedAt int64  `json:"savedAt"`
	UsedAt  int64  `json:"usedAt,omitempty"`

	file string
}

type codexCurrent struct {
	SignedIn bool   `json:"signedIn"`
	Email    string `json:"email,omitempty"`
	Plan     string `json:"plan,omitempty"`
}

type codexAccountsState struct {
	Supported bool                `json:"supported"`
	SignedIn  bool                `json:"signedIn"`
	Current   *codexCurrent       `json:"current,omitempty"`
	Accounts  []codexSavedAccount `json:"accounts"`
}

var codexIDUnsafe = regexp.MustCompile(`[^A-Za-z0-9._@+-]+`)

func (h *Handler) codexAuthPath() string {
	// CODEX_HOME wins when the CLI is told to use another directory.
	if v := strings.TrimSpace(os.Getenv("CODEX_HOME")); v != "" {
		p := filepath.Join(v, "auth.json")
		if _, err := os.Stat(p); err == nil {
			return p
		}
	}
	// Newer codex builds have moved this file around, so take the first one that exists.
	candidates := []string{
		filepath.Join(h.Cfg.HomeDir, ".codex", "auth.json"),
		filepath.Join(h.Cfg.HomeDir, ".config", "codex", "auth.json"),
		filepath.Join(h.Cfg.HomeDir, ".codex", "credentials.json"),
		filepath.Join(h.Cfg.HomeDir, ".local", "share", "codex", "auth.json"),
	}
	for _, c := range candidates {
		if _, err := os.Stat(c); err == nil {
			return c
		}
	}
	return candidates[0]
}

func (h *Handler) codexAccountsDir() string {
	return filepath.Join(h.Cfg.HomeDir, ".codex", "accounts")
}

// decodeJWTPart base64url-decodes one segment of a JWT (no padding).
func decodeJWTPart(part string) ([]byte, error) {
	return base64.RawURLEncoding.DecodeString(strings.TrimRight(part, "="))
}

func tailStr(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[len(s)-n:]
}

// codexIdentity reads the parts of auth.json we can show: the email/plan carried in the
// ChatGPT id_token, or the tail of a plain API key.
func codexIdentity(raw []byte) (email, plan string, ok bool) {
	var m map[string]interface{}
	if json.Unmarshal(raw, &m) != nil {
		return "", "", false
	}
	if t, _ := m["tokens"].(map[string]interface{}); t != nil {
		if idt, _ := t["id_token"].(string); idt != "" {
			parts := strings.Split(idt, ".")
			if len(parts) >= 2 {
				if payload, err := decodeJWTPart(parts[1]); err == nil {
					var c map[string]interface{}
					if json.Unmarshal(payload, &c) == nil {
						email, _ = c["email"].(string)
						plan, _ = c["chatgpt_plan_type"].(string)
					}
				}
			}
		}
	}
	if email == "" {
		if k, _ := m["OPENAI_API_KEY"].(string); k != "" {
			email = "API key ..." + tailStr(k, 4)
		}
	}
	if email == "" {
		return "", "", false
	}
	return email, plan, true
}

// codexAccountID turns a label into a safe file name.
func codexAccountID(label string) string {
	id := codexIDUnsafe.ReplaceAllString(strings.TrimSpace(label), "-")
	id = strings.Trim(id, "-.")
	if len(id) > 64 {
		id = id[:64]
	}
	return id
}

func (h *Handler) readCodexSaved() []codexSavedAccount {
	dir := h.codexAccountsDir()
	entries, err := os.ReadDir(dir)
	if err != nil {
		return nil
	}
	out := make([]codexSavedAccount, 0, len(entries))
	for _, e := range entries {
		if e.IsDir() || !strings.HasSuffix(e.Name(), ".json") {
			continue
		}
		full := filepath.Join(dir, e.Name())
		raw, err := os.ReadFile(full)
		if err != nil {
			continue
		}
		acc := codexSavedAccount{ID: strings.TrimSuffix(e.Name(), ".json"), file: full}
		acc.Email, acc.Plan, _ = codexIdentity(raw)
		if acc.Email == "" {
			acc.Email = acc.ID
		}
		if fi, err := e.Info(); err == nil {
			acc.SavedAt = fi.ModTime().UnixMilli()
		}
		out = append(out, acc)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].SavedAt > out[j].SavedAt })
	return out
}

func (h *Handler) codexAccountsState() codexAccountsState {
	st := codexAccountsState{Supported: true, Accounts: h.readCodexSaved()}
	if raw, err := os.ReadFile(h.codexAuthPath()); err == nil {
		email, plan, ok := codexIdentity(raw)
		if ok {
			st.SignedIn = true
			st.Current = &codexCurrent{SignedIn: true, Email: email, Plan: plan}
		}
	}
	if st.Accounts == nil {
		st.Accounts = []codexSavedAccount{}
	}
	return st
}

// CodexAccountsHandler serves /api/codex/accounts.
//
//	GET                       -> state
//	POST ?action=save&label=  -> copy the live login into a saved slot
//	POST ?action=switch&id=   -> make a saved slot the live login
//	POST ?action=delete&id=   -> drop a saved slot
func (h *Handler) CodexAccountsHandler(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		writeJSON(w, http.StatusOK, h.codexAccountsState())
		return
	}
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	q := r.URL.Query()
	action := q.Get("action")
	live := h.codexAuthPath()

	switch action {
	case "save":
		raw, err := os.ReadFile(live)
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "No Codex login on the server yet. Sign in first."})
			return
		}
		label := q.Get("label")
		if strings.TrimSpace(label) == "" {
			label, _, _ = codexIdentity(raw)
			if label == "" {
				label = time.Now().Format("2006-01-02-1504")
			}
		}
		id := codexAccountID(label)
		if id == "" {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "Pick a name for this account."})
			return
		}
		if err := os.MkdirAll(h.codexAccountsDir(), 0o700); err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}
		if err := config.WritePrivateFile(filepath.Join(h.codexAccountsDir(), id+".json"), raw); err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}

	case "switch":
		id := codexAccountID(q.Get("id"))
		if id == "" {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "No account given."})
			return
		}
		raw, err := os.ReadFile(filepath.Join(h.codexAccountsDir(), id+".json"))
		if err != nil {
			writeJSON(w, http.StatusNotFound, map[string]string{"error": "No saved account " + id})
			return
		}
		if err := config.WritePrivateFile(live, raw); err != nil {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}

	case "delete":
		id := codexAccountID(q.Get("id"))
		if id == "" {
			writeJSON(w, http.StatusBadRequest, map[string]string{"error": "No account given."})
			return
		}
		if err := os.Remove(filepath.Join(h.codexAccountsDir(), id+".json")); err != nil && !errors.Is(err, os.ErrNotExist) {
			writeJSON(w, http.StatusInternalServerError, map[string]string{"error": err.Error()})
			return
		}

	default:
		writeJSON(w, http.StatusNotFound, map[string]string{"error": "unknown action " + action})
		return
	}

	writeJSON(w, http.StatusOK, h.codexAccountsState())
}
