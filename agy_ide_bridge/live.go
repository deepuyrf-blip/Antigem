package main

import (
	"encoding/json"
	"net/http"
	"os/exec"
	"strconv"
	"strings"
)

// liveHandler serves the agent's tmux screen so the app can show what it is doing while it works.
//
//	GET /api/live/sessions                          -> {"sessions":["antigem", ...]}
//	GET /api/live/capture?session=NAME&lines=N      -> {"session":"...","text":"..."}
type liveHandler struct{}

func (liveHandler) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	path := strings.TrimPrefix(r.URL.Path, "/api/live")

	switch path {
	case "/sessions":
		out, err := exec.Command("tmux", "list-sessions", "-F", "#{session_name}").Output()
		names := []string{}
		if err == nil {
			for _, l := range strings.Split(strings.TrimSpace(string(out)), "\n") {
				if l != "" {
					names = append(names, l)
				}
			}
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"sessions": names})

	case "/capture":
		sess := r.URL.Query().Get("session")
		if sess == "" {
			sess = "antigem"
		}
		lines := 60
		if n, err := strconv.Atoi(r.URL.Query().Get("lines")); err == nil && n > 0 && n <= 500 {
			lines = n
		}
		out, err := exec.Command("tmux", "capture-pane", "-pt", sess).Output()
		if err != nil {
			w.WriteHeader(http.StatusNotFound)
			_ = json.NewEncoder(w).Encode(map[string]any{"error": "session not found", "session": sess})
			return
		}
		all := strings.Split(strings.TrimRight(string(out), "\n"), "\n")
		if len(all) > lines {
			all = all[len(all)-lines:]
		}
		_ = json.NewEncoder(w).Encode(map[string]any{"session": sess, "text": strings.Join(all, "\n")})

	default:
		w.WriteHeader(http.StatusNotFound)
		_ = json.NewEncoder(w).Encode(map[string]any{"error": "unknown path"})
	}
}
