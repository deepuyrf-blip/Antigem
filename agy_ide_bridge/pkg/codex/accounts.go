package codex

// Codex account switcher.
//
// The Codex CLI keeps its ChatGPT login in ~/.codex/auth.json. Switching accounts is therefore: keep a copy of that
// file per account in ~/.codex/antigem-accounts/<name>.json, write another copy in its place, then restart the
// app-server so it picks the new login up. Tokens never leave the bridge; the app only gets emails and dates.

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

const codexAccountsDirName = "antigem-accounts"

var codexAccountsMu sync.Mutex

type codexSavedAccount struct {
	Name    string                 `json:"name"`
	Email   string                 `json:"email"`
	SavedAt int64                  `json:"savedAt"`
	UsedAt  int64                  `json:"usedAt"`
	Auth    map[string]interface{} `json:"auth"`
}

func (m *Manager) codexAuthPath() string {
	return filepath.Join(m.HomeDir, ".codex", "auth.json")
}

func (m *Manager) codexAccountsDir() string {
	return filepath.Join(m.HomeDir, ".codex", codexAccountsDirName)
}

func readCodexAuth(path string) (map[string]interface{}, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var v map[string]interface{}
	if err := json.Unmarshal(data, &v); err != nil {
		return nil, err
	}
	return v, nil
}

// codexAuthEmail reads the email out of the id_token JWT when there is one (ChatGPT logins carry it).
func codexAuthEmail(a map[string]interface{}) string {
	t, _ := a["tokens"].(map[string]interface{})
	if t == nil {
		t = a
	}
	raw, _ := t["id_token"].(string)
	if raw == "" {
		raw, _ = t["access_token"].(string)
	}
	parts := strings.Split(raw, ".")
	if len(parts) < 2 {
		return ""
	}
	payload, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		return ""
	}
	var claims map[string]interface{}
	if json.Unmarshal(payload, &claims) != nil {
		return ""
	}
	for _, k := range []string{"email", "preferred_username", "name"} {
		if s, _ := claims[k].(string); s != "" {
			return s
		}
	}
	return ""
}

// codexAuthKey identifies a login: the refresh token, else the whole file's hash.
func codexAuthKey(a map[string]interface{}) string {
	t, _ := a["tokens"].(map[string]interface{})
	if t != nil {
		if s, _ := t["refresh_token"].(string); s != "" {
			return s
		}
	}
	b, _ := json.Marshal(a)
	sum := sha256.Sum256(b)
	return hex.EncodeToString(sum[:])
}

func codexAccountFile(name string) string {
	clean := strings.Map(func(r rune) rune {
		switch {
		case r >= 'a' && r <= 'z', r >= 'A' && r <= 'Z', r >= '0' && r <= '9', r == '@', r == '.', r == '_', r == '-':
			return r
		}
		return '_'
	}, name)
	if clean == "" {
		clean = "account"
	}
	return clean + ".json"
}

func (m *Manager) readCodexSaved() []codexSavedAccount {
	entries, err := os.ReadDir(m.codexAccountsDir())
	if err != nil {
		return nil
	}
	var out []codexSavedAccount
	for _, e := range entries {
		if e.IsDir() || !strings.HasSuffix(e.Name(), ".json") {
			continue
		}
		data, err := os.ReadFile(filepath.Join(m.codexAccountsDir(), e.Name()))
		if err != nil {
			continue
		}
		var s codexSavedAccount
		if json.Unmarshal(data, &s) == nil && s.Auth != nil {
			if s.Email == "" {
				s.Email = codexAuthEmail(s.Auth)
			}
			if s.Name == "" {
				s.Name = s.Email
			}
			out = append(out, s)
		}
	}
	sort.Slice(out, func(i, j int) bool { return out[i].SavedAt > out[j].SavedAt })
	return out
}

func (m *Manager) writeCodexSaved(s codexSavedAccount) error {
	if err := os.MkdirAll(m.codexAccountsDir(), 0o700); err != nil {
		return err
	}
	b, err := json.MarshalIndent(s, "", "  ")
	if err != nil {
		return err
	}
	return os.WriteFile(filepath.Join(m.codexAccountsDir(), codexAccountFile(s.Name)), b, 0o600)
}

func (m *Manager) codexAccountsState() map[string]interface{} {
	live, liveErr := readCodexAuth(m.codexAuthPath())
	saved := m.readCodexSaved()
	liveKey := ""
	current := map[string]interface{}{"signedIn": false}
	if live != nil {
		liveKey = codexAuthKey(live)
		email := codexAuthEmail(live)
		savedHit := false
		for _, s := range saved {
			if codexAuthKey(s.Auth) == liveKey {
				savedHit = true
				break
			}
		}
		current["signedIn"] = true
		current["email"] = email
		current["saved"] = savedHit
	} else if liveErr != nil && !errors.Is(liveErr, os.ErrNotExist) {
		current["error"] = liveErr.Error()
	}
	list := make([]map[string]interface{}, 0, len(saved))
	for _, s := range saved {
		list = append(list, map[string]interface{}{
			"name":    s.Name,
			"email":   s.Email,
			"savedAt": s.SavedAt,
			"usedAt":  s.UsedAt,
			"active":  liveKey != "" && codexAuthKey(s.Auth) == liveKey,
		})
	}
	return map[string]interface{}{"success": true, "current": current, "accounts": list}
}

type codexAccountsReq struct {
	Email       string `json:"email"`
	SaveCurrent bool   `json:"saveCurrent"`
	Force       bool   `json:"force"`
}

// handleAccounts serves /api/codex/accounts and /api/codex/accounts/{save,switch,delete,clear}.
func (m *Manager) handleAccounts(w http.ResponseWriter, r *http.Request) {
	action := strings.Trim(strings.TrimPrefix(r.URL.Path, "/api/codex/accounts"), "/")
	codexAccountsMu.Lock()
	defer codexAccountsMu.Unlock()

	if action == "" {
		writeJSON(w, http.StatusOK, m.codexAccountsState())
		return
	}
	if r.Method != http.MethodPost {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]interface{}{"success": false, "error": "method not allowed"})
		return
	}
	var req codexAccountsReq
	_ = json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10)).Decode(&req)

	live, _ := readCodexAuth(m.codexAuthPath())
	saved := m.readCodexSaved()
	isSaved := func() bool {
		if live == nil {
			return true
		}
		k := codexAuthKey(live)
		for _, s := range saved {
			if codexAuthKey(s.Auth) == k {
				return true
			}
		}
		return false
	}
	saveLive := func() error {
		if live == nil {
			return nil
		}
		email := codexAuthEmail(live)
		name := email
		if name == "" {
			name = "account-" + codexAuthKey(live)[:8]
		}
		return m.writeCodexSaved(codexSavedAccount{
			Name: name, Email: email, SavedAt: time.Now().Unix(),
			UsedAt: time.Now().Unix(), Auth: live,
		})
	}

	switch action {
	case "save":
		if live == nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": "not signed in"})
			return
		}
		if err := saveLive(); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, m.codexAccountsState())
	case "switch":
		var target *codexSavedAccount
		for i := range saved {
			if strings.EqualFold(saved[i].Email, req.Email) || strings.EqualFold(saved[i].Name, req.Email) {
				target = &saved[i]
				break
			}
		}
		if target == nil {
			writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "account not found"})
			return
		}
		if !isSaved() && !req.Force {
			writeJSON(w, http.StatusConflict, map[string]interface{}{"success": false, "error": "current_not_saved", "email": codexAuthEmail(live)})
			return
		}
		if !isSaved() && req.SaveCurrent {
			_ = saveLive()
		}
		if err := os.MkdirAll(filepath.Dir(m.codexAuthPath()), 0o700); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		b, _ := json.MarshalIndent(target.Auth, "", "  ")
		if err := os.WriteFile(m.codexAuthPath(), b, 0o600); err != nil {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		target.UsedAt = time.Now().Unix()
		_ = m.writeCodexSaved(*target)
		// the app-server holds the old login in memory: restart it so the new one is used
		m.Stop()
		writeJSON(w, http.StatusOK, m.codexAccountsState())
	case "delete":
		p := filepath.Join(m.codexAccountsDir(), codexAccountFile(req.Email))
		for _, s := range saved {
			if strings.EqualFold(s.Email, req.Email) || strings.EqualFold(s.Name, req.Email) {
				p = filepath.Join(m.codexAccountsDir(), codexAccountFile(s.Name))
				break
			}
		}
		if err := os.Remove(p); err != nil && !errors.Is(err, os.ErrNotExist) {
			writeJSON(w, http.StatusOK, map[string]interface{}{"success": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, m.codexAccountsState())
	case "clear":
		if !isSaved() && !req.Force {
			writeJSON(w, http.StatusConflict, map[string]interface{}{"success": false, "error": "current_not_saved", "email": codexAuthEmail(live)})
			return
		}
		if !isSaved() && req.SaveCurrent {
			_ = saveLive()
		}
		_ = os.Remove(m.codexAuthPath())
		m.Stop()
		writeJSON(w, http.StatusOK, m.codexAccountsState())
	default:
		writeJSON(w, http.StatusNotFound, map[string]interface{}{"success": false, "error": "unknown action"})
	}
}
