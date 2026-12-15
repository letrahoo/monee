package httpapi

import (
	"encoding/json"
	"html"
	"io"
	"net/http"
	"net/http/cookiejar"
	"net/http/httptest"
	"regexp"
	"strings"
	"testing"

	"github.com/letrahoo/monee/server/internal/ledger"
)

// Separate clients exercise the same redirects, cookies, admission and ledger
// middleware as the Web preview. No test creates a session on a user's behalf.
func TestFamilyPreviewFlow(t *testing.T) {
	ts := httptest.NewUnstartedServer(nil)
	origin := "http://" + ts.Listener.Addr().String()
	ts.Config.Handler = familyPreview(t, origin, t.TempDir())
	ts.Start()
	defer ts.Close()
	type browser struct {
		client *http.Client
		csrf   string
	}
	send := func(b browser, path, body, ledgerID, key string, status int) string {
		t.Helper()
		method := "GET"
		if body != "" {
			method = "POST"
		}
		req, e := http.NewRequest(method, origin+path, strings.NewReader(body))
		if e != nil {
			t.Fatal(e)
		}
		if body != "" {
			req.Header.Set("Origin", origin)
			req.Header.Set("Content-Type", "application/json")
			req.Header.Set("X-Monee-CSRF", b.csrf)
		}
		if ledgerID != "" {
			req.Header.Set("X-Monee-Ledger", ledgerID)
		}
		if key != "" {
			req.Header.Set("Idempotency-Key", key)
		}
		res, e := b.client.Do(req)
		if e != nil {
			t.Fatal(e)
		}
		defer res.Body.Close()
		data, e := io.ReadAll(res.Body)
		if e != nil {
			t.Fatal(e)
		}
		if res.StatusCode != status {
			t.Fatalf("path %s got %d expected %d", req.URL.Path, res.StatusCode, status)
		}
		return string(data)
	}
	signIn := func(code string) browser {
		t.Helper()
		jar, _ := cookiejar.New(nil)
		b := browser{client: &http.Client{Jar: jar, CheckRedirect: func(req *http.Request, via []*http.Request) error {
			if req.URL.Host != ts.Listener.Addr().String() || len(via) > 5 {
				t.Fatal("unexpected redirect")
			}
			if req.URL.Path == "/" {
				return http.ErrUseLastResponse
			}
			return nil
		}}}
		chooser := send(b, "/preview", "", "", "", 200)
		link := regexp.MustCompile(`href="(/auth/callback/github\?code=` + code + `&amp;state=[^"]+)"`).FindStringSubmatch(chooser)
		if len(link) != 2 {
			t.Fatal("missing account option")
		}
		send(b, html.UnescapeString(link[1]), "", "", "", 303)
		var me struct {
			CSRF string `json:"csrfToken"`
			User struct {
				Allowed bool
				Role    string
			}
		}
		if json.Unmarshal([]byte(send(b, "/api/v1/auth/me", "", "", "", 200)), &me) != nil || me.CSRF == "" || me.User.Allowed != (code != "blocked") || me.User.Role == "superadmin" {
			t.Fatal("unexpected admission or elevated role")
		}
		b.csrf = me.CSRF
		return b
	}
	const books = "/api/v1/ledgers"
	const tx = "/api/v1/transactions"
	const dash = "/api/v1/dashboard"
	const input = `{"type":"expense","date":"2026-12-15","currency":"CNY","amount":"31.20","merchant":"合成午餐","account":"现金","source":"手动记账","category":"餐饮"}`
	const key = "family-idempotent-test-01"
	owner, editor, reader, blocked := signIn("owner"), signIn("editor"), signIn("reader"), signIn("blocked")
	send(blocked, books, "", "", "", 403)
	var list struct{ Ledgers []ledger.LedgerInfo }
	if json.Unmarshal([]byte(send(owner, books, "", "", "", 200)), &list) != nil || len(list.Ledgers) != 1 || list.Ledgers[0].MemberCount != 1 {
		t.Fatal("owner ledger")
	}
	id := list.Ledgers[0].ID
	for _, b := range []browser{editor, reader} {
		send(b, dash, "", id, "", 403)
		var invites struct{ Invitations []ledger.Invitation }
		if json.Unmarshal([]byte(send(b, "/api/v1/invitations", "", "", "", 200)), &invites) != nil || len(invites.Invitations) != 1 || invites.Invitations[0].LedgerID != id {
			t.Fatal("missing invitation")
		}
		respond := "/api/v1/invitations/" + invites.Invitations[0].ID + "/respond"
		send(browser{client: b.client}, respond, `{"accept":true}`, "", "", 403)
		send(b, respond, `{"accept":true}`, "", "", 200)
		send(b, dash, "", id, "", 200)
	}
	if json.Unmarshal([]byte(send(owner, books, "", "", "", 200)), &list) != nil || len(list.Ledgers) != 1 || list.Ledgers[0].MemberCount != 3 {
		t.Fatal("accepted member count or private book isolation")
	}
	send(reader, tx, input, id, key, 403)
	saved := send(editor, tx, input, id, key, 201)
	if saved != send(editor, tx, input, id, key, 201) {
		t.Fatal("idempotent retry changed receipt")
	}
	send(editor, tx, strings.Replace(input, "31.20", "31.21", 1), id, key, 409)
	for _, b := range []browser{reader, owner} {
		if strings.Count(send(b, dash+"?month=2026-12", "", id, "", 200), "合成午餐") != 1 {
			t.Fatal("entry missing or duplicated")
		}
	}
	send(editor, "/api/v1/auth/logout", "{}", "", "", 200)
	send(editor, books, "", "", "", 401)
	send(owner, books, "", "", "", 200)
}
