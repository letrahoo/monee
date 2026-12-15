package auth

import (
	"crypto/subtle"
	"net/http"
)

// A system browser only completes OAuth. Its cookie jar never receives the
// embedded client's session. The application window holds two independent
// proofs: a short-lived HttpOnly cookie and a verifier kept in page memory.
const windowCookie = "__Host-monee-lework"

func setWindowCookie(w http.ResponseWriter, secret string, age int) {
	// Starting again in this container supersedes its previous attempt.
	http.SetCookie(w, &http.Cookie{Name: windowCookie, Value: secret, Path: "/", Secure: true,
		HttpOnly: true, SameSite: http.SameSiteStrictMode, MaxAge: age})
}

func (s *Service) setSessionCookie(w http.ResponseWriter, token string) {
	http.SetCookie(w, &http.Cookie{Name: s.sessionCookie(), Value: token, Path: "/api/", HttpOnly: true,
		Secure: s.secureCookies, SameSite: http.SameSiteLaxMode, MaxAge: int(sessionLifetime.Seconds())})
}

func (s *Service) leworkOrigin(w http.ResponseWriter, r *http.Request) bool {
	if !s.secureCookies || r.Header.Get("Origin") != s.baseURL || r.Header.Get("Authorization") != "" {
		errorResponse(w, 403, "origin", "请从原来的安全页面继续登录")
		return false
	}
	// Never silently replace another account if it logged in while OAuth ran.
	if _, err := r.Cookie(s.sessionCookie()); err == nil {
		user, ok := s.user(w, r, false)
		if !ok {
			return false
		}
		if user != nil {
			errorResponse(w, 409, "session_changed", "登录状态已变化，请刷新页面")
			return false
		}
	}
	return true
}

func (s *Service) leworkResult(w http.ResponseWriter, r *http.Request) {
	action := r.PathValue("action")
	if action != "poll" && action != "cancel" {
		http.NotFound(w, r)
		return
	}
	if !s.leworkOrigin(w, r) {
		return
	}
	var input struct{ ID, Verifier string }
	if !readJSON(w, r, &input) {
		return
	}
	c, err := r.Cookie(windowCookie)
	s.mu.Lock()
	s.cleanupLocked()
	f := s.flows[input.ID]
	if err != nil || f == nil || f.Client != "lework" || !proofPattern.MatchString(input.Verifier) ||
		subtle.ConstantTimeCompare([]byte(digest(c.Value)), []byte(f.WindowDigest)) != 1 ||
		subtle.ConstantTimeCompare([]byte(digest(input.Verifier)), []byte(f.Challenge)) != 1 {
		s.mu.Unlock()
		errorResponse(w, 401, "login_expired", "登录请求无效或已过期，请重新登录")
		return
	}
	status, identity := f.Status, f.Identity
	if action == "cancel" {
		status = "cancelled"
	}
	if status == "pending" || status == "exchanging" {
		s.mu.Unlock()
		jsonResponse(w, 200, map[string]string{"status": "pending"})
		return
	}
	delete(s.flows, input.ID)
	s.mu.Unlock()
	setWindowCookie(w, "", -1)
	if status == "complete" {
		token, err := s.store.CreateSession(identity)
		if err != nil {
			errorResponse(w, 500, "internal", "无法创建会话")
			return
		}
		s.setSessionCookie(w, token)
	}
	jsonResponse(w, 200, map[string]string{"status": status})
}
