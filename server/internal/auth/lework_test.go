package auth

import (
	"encoding/json"
	"net/http"
	"net/url"
	"strings"
	"testing"
	"time"
)

const portalOrigin = "https://ledger.example.test"

func portalAttempt(t *testing.T, h http.Handler) (startedFlow, map[string]string, []*http.Cookie) {
	t.Helper()
	proof := randomToken()
	w := call(h, "POST", "/api/v1/auth/start", map[string]string{"provider": "github", "client": "lework", "challenge": digest(proof)}, nil, map[string]string{"Origin": portalOrigin})
	var start struct{ ID, URL string }
	if w.Code != 200 || json.Unmarshal(w.Body.Bytes(), &start) != nil {
		t.Fatalf("start %d", w.Code)
	}
	cookies := w.Result().Cookies()
	if len(cookies) != 1 || cookies[0].Name != windowCookie || !cookies[0].HttpOnly || !cookies[0].Secure || cookies[0].SameSite != http.SameSiteStrictMode {
		t.Fatal("unprotected portal binding")
	}
	w = call(h, "GET", start.URL, nil, nil, nil)
	dest, _ := url.Parse(w.Header().Get("Location"))
	if w.Code != 303 || dest.Query().Get("state") == "" {
		t.Fatal("begin failed")
	}
	return startedFlow{start.ID, dest.Query().Get("state"), w.Result().Cookies()[0]}, map[string]string{"id": start.ID, "verifier": proof}, cookies
}

func portalForTest(t *testing.T) (*Service, http.Handler) {
	t.Helper()
	s := NewService(testStore(t), map[string]Provider{"github": fakeProvider{rootIdentity}}, portalOrigin)
	mux := http.NewServeMux()
	s.Register(mux)
	return s, mux
}

func TestLeworkSessionOnlyInOriginalWindow(t *testing.T) {
	s, h := portalForTest(t)
	f, body, window := portalAttempt(t, h)
	headers := map[string]string{"Origin": portalOrigin}
	const poll = "/api/v1/auth/lework/poll"
	if w := call(h, "POST", poll, body, window, headers); w.Code != 200 || !strings.Contains(w.Body.String(), "pending") || len(w.Result().Cookies()) != 0 {
		t.Fatal("poll before callback")
	}
	w := callbackFlow(h, f, []*http.Cookie{f.cookie})
	if w.Header().Get("Location") != "/auth/result?status=lework" {
		t.Fatal("wrong completion page")
	}
	for _, c := range w.Result().Cookies() {
		if c.Name == s.sessionCookie() {
			t.Fatal("session in system browser")
		}
	}
	for _, tc := range []struct {
		path          string
		body, headers map[string]string
		cookies       []*http.Cookie
		code          int
	}{
		{poll, body, nil, window, 403},
		{poll, body, map[string]string{"Origin": "https://other.example.test"}, window, 403},
		{poll, body, headers, nil, 401},
		{poll, body, headers, []*http.Cookie{{Name: windowCookie, Value: randomToken()}}, 401},
		{poll, map[string]string{"id": f.id, "verifier": randomToken()}, headers, window, 401},
		{"/api/v1/auth/native/poll", body, headers, window, 401},
	} {
		if w = call(h, "POST", tc.path, tc.body, tc.cookies, tc.headers); w.Code != tc.code || len(w.Result().Cookies()) != 0 {
			t.Fatalf("bad redemption got %d, want %d", w.Code, tc.code)
		}
	}
	w = call(h, "POST", poll, body, window, headers)
	if w.Code != 200 || strings.TrimSpace(w.Body.String()) != `{"status":"complete"}` || w.Header().Get("Cache-Control") != "no-store" {
		t.Fatal("invalid redemption response")
	}
	var session *http.Cookie
	for _, c := range w.Result().Cookies() {
		if c.Name == s.sessionCookie() {
			session = c
		}
	}
	if session == nil || !session.Secure || !session.HttpOnly || session.Path != "/api/" {
		t.Fatal("missing session protections")
	}
	mustUser(t, s.store, session.Value, true)
	if w = call(h, "POST", poll, body, window, headers); w.Code != 401 {
		t.Fatal("redemption replay")
	}
	if w = call(h, "POST", "/api/v1/auth/logout", map[string]any{}, []*http.Cookie{session}, headers); w.Code != 403 {
		t.Fatal("CSRF missing")
	}
}

func TestLeworkCancellationExpiryAndIdentityChange(t *testing.T) {
	s, h := portalForTest(t)
	headers := map[string]string{"Origin": portalOrigin}
	const poll = "/api/v1/auth/lework/poll"
	f, body, window := portalAttempt(t, h)
	if w := call(h, "POST", "/api/v1/auth/lework/cancel", body, window, headers); w.Code != 200 || !strings.Contains(w.Body.String(), "cancelled") {
		t.Fatal("cancel")
	}
	if w := callbackFlow(h, f, []*http.Cookie{f.cookie}); w.Header().Get("Location") != "/auth/result?status=invalid" {
		t.Fatal("late callback")
	}
	f, body, window = portalAttempt(t, h)
	s.flows[f.id].Expires = time.Now().Add(-time.Second)
	if w := call(h, "POST", poll, body, window, headers); w.Code != 401 {
		t.Fatal("expiry")
	}
	f, body, window = portalAttempt(t, h)
	callbackFlow(h, f, []*http.Cookie{f.cookie})
	token := sessionFor(t, s.store, rootIdentity)
	headers["X-Monee-CSRF"] = csrfToken(token)
	window = append(window, &http.Cookie{Name: s.sessionCookie(), Value: token})
	if w := call(h, "POST", poll, body, window, headers); w.Code != 409 || len(w.Result().Cookies()) > 0 {
		t.Fatal("silently replaced active session")
	}
	desktop := startFlow(t, h, "desktop", digest(body["verifier"]))
	body["id"] = desktop.id
	if w := call(h, "POST", poll, body, window[:1], headers); w.Code != 401 {
		t.Fatal("desktop flow accepted")
	}
}

func TestLeworkBrowserCannotContinueIntoLedger(t *testing.T) {
	_, h := portalForTest(t)
	f, body, window := portalAttempt(t, h)
	w := call(h, "GET", "/auth/callback/github?error=access_denied&state="+f.state, nil, []*http.Cookie{f.cookie}, nil)
	if w.Header().Get("Location") != "/auth/result?status=lework_cancelled" {
		t.Fatal("provider cancellation must return to Lework")
	}
	for _, status := range []string{"lework", "lework_failed", "lework_invalid", "lework_cancelled"} {
		page := call(h, "GET", "/auth/result?status="+status, nil, nil, nil)
		if page.Code != 200 || strings.Contains(page.Body.String(), "href=") || !strings.Contains(page.Body.String(), "Monee") {
			t.Fatal("unexpected system browser navigation")
		}
	}
	w = call(h, "POST", "/api/v1/auth/lework/poll", body, window, map[string]string{"Origin": portalOrigin})
	if w.Code != 200 || !strings.Contains(w.Body.String(), "failed") {
		t.Fatal("cancelled login is not terminal")
	}
}

func TestLeworkOnlyOneConcurrentClaimSucceeds(t *testing.T) {
	_, h := portalForTest(t)
	f, body, window := portalAttempt(t, h)
	callbackFlow(h, f, []*http.Cookie{f.cookie})
	codes := make(chan int, 2)
	for range 2 {
		go func() {
			codes <- call(h, "POST", "/api/v1/auth/lework/poll", body, window, map[string]string{"Origin": portalOrigin}).Code
		}()
	}
	first, second := <-codes, <-codes
	if !(first == 200 && second == 401 || first == 401 && second == 200) {
		t.Fatalf("concurrent claims returned %d and %d", first, second)
	}
}

func TestLeworkStartRequiresSecureOriginAndProof(t *testing.T) {
	_, secure := portalForTest(t)
	_, plain := serviceForTest(t)
	body := map[string]string{"client": "lework", "provider": "github", "challenge": randomToken()}
	headers := map[string]string{"Origin": portalOrigin}
	const start = "/api/v1/auth/start"
	if call(plain, "POST", start, body, nil, map[string]string{"Origin": "http://127.0.0.1:4173"}).Code != 403 {
		t.Fatal("plaintext")
	}
	if call(secure, "POST", start, body, nil, nil).Code != 403 {
		t.Fatal("missing origin")
	}
	body["intent"] = "link"
	if call(secure, "POST", start, body, nil, headers).Code != 422 {
		t.Fatal("link")
	}
	delete(body, "intent")
	delete(body, "challenge")
	if call(secure, "POST", start, body, nil, headers).Code != 422 {
		t.Fatal("missing challenge")
	}
}
