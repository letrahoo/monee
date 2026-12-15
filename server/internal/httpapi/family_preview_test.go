package httpapi

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"html/template"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/letrahoo/monee/server/internal/auth"
	"github.com/letrahoo/monee/server/internal/ledger"
)

// Test-only provider. The regular OAuth start, callback binding, cookie, CSRF,
// admission and ledger checks still run. There is no runtime test credential.
type familyProvider struct{ browserFixtureProvider }
type familyPersona struct{ Code, Subject, Name, Detail string }

var familyPeople = []familyPersona{
	{"owner", "50101", "小禾", "账本所有者 · 查看家庭流水"},
	{"editor", "50102", "小林", "可编辑 · 接受邀请后记一笔"},
	{"reader", "50103", "小川", "只读 · 接受邀请后查账"},
	{"blocked", "50104", "访客", "未获准 · 验证访问限制"},
}

func (p familyProvider) Exchange(_ context.Context, code, verifier, nonce string) (auth.Identity, error) {
	if verifier != "" && nonce != "" {
		for _, person := range familyPeople {
			if person.Code == code {
				return auth.Identity{Provider: "github", Subject: person.Subject, Username: "fixture-" + code, DisplayName: person.Name}, nil
			}
		}
	}
	return auth.Identity{}, errors.New("unknown test identity")
}

func familyPreview(t *testing.T, origin, webDir string) http.Handler {
	t.Helper()
	u, err := url.Parse(origin)
	if err != nil {
		t.Fatal(err)
	}
	db := filepath.Join(t.TempDir(), "application.db")
	data, err := ledger.Open(db)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { data.Close() })
	// A non-interactive fixture administrator only seeds the allowlist.
	admin := auth.Identity{Provider: "github", Subject: "50100", Username: "fixture-admin"}
	access, err := auth.Open(db, []auth.Selector{{Provider: admin.Provider, Kind: "subject", Value: admin.Subject}})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { access.Close() })
	if err = access.RememberIdentity(admin); err != nil {
		t.Fatal(err)
	}
	provider := familyProvider{browserFixtureProvider{origin, "github"}}
	ids := map[string]string{}
	for _, person := range familyPeople {
		if person.Code == "blocked" {
			continue
		}
		identity, err := provider.Exchange(context.Background(), person.Code, "seed", "seed")
		if err != nil {
			t.Fatal(err)
		}
		if _, err = access.Add(admin, auth.Selector{Provider: "github", Kind: "subject", Value: person.Subject}, ""); err != nil {
			t.Fatal(err)
		}
		if err = access.RememberIdentity(identity); err != nil {
			t.Fatal(err)
		}
		id, err := access.AccountID(identity)
		if err != nil {
			t.Fatal(err)
		}
		if err = access.Rename(id, person.Name); err != nil {
			t.Fatal(err)
		}
		ids[person.Code] = id
	}
	family, err := data.CreateLedger(ids["owner"], "家庭日用")
	if err != nil {
		t.Fatal(err)
	}
	scoped, err := data.Scoped(ids["owner"], family.ID)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = data.CreateLedger(ids["editor"], "我的日常"); err != nil {
		t.Fatal(err)
	}
	for code, role := range map[string]string{"editor": "editor", "reader": "viewer"} {
		if err = scoped.Invite(ids[code], role); err != nil {
			t.Fatal(err)
		}
	}
	day := time.Now().UTC().Add(8 * time.Hour).Format("2006-01-02")
	for i, row := range []struct{ title, category, amount string }{
		{"周末采购", "日用", "126.80"}, {"地铁出行", "交通", "6.00"}, {"早餐", "餐饮", "18.50"},
	} {
		_, err = scoped.Create(ledger.Input{Date: day, Type: "expense", Amount: row.amount, Currency: "CNY", Merchant: row.title, Source: "手动记账", Account: "现金", Category: row.category}, fmt.Sprintf("family-preview-%04d", i))
		if err != nil {
			t.Fatal(err)
		}
	}
	api := API{Store: data, Auth: auth.NewService(access, map[string]auth.Provider{"github": provider}, origin), Host: u.Host, Origin: origin, WebDir: webDir}.Handler()
	mux := http.NewServeMux()
	// Start the same web sign-in as the ordinary login button and follow its one-use ticket.
	mux.HandleFunc("GET /preview", func(w http.ResponseWriter, r *http.Request) {
		start := httptest.NewRequest("POST", origin+"/api/v1/auth/start", strings.NewReader(`{"client":"web","provider":"github"}`))
		start.Header.Set("Content-Type", "application/json")
		start.Header.Set("Origin", origin)
		result := httptest.NewRecorder()
		api.ServeHTTP(result, start)
		var flow struct{ URL string }
		if result.Code != 200 || json.Unmarshal(result.Body.Bytes(), &flow) != nil || !strings.HasPrefix(flow.URL, origin+"/auth/begin?ticket=") {
			http.Error(w, "无法开始模拟登录", 503)
			return
		}
		http.Redirect(w, r, flow.URL, http.StatusSeeOther)
	})
	mux.HandleFunc("GET /fixture/choose", func(w http.ResponseWriter, r *http.Request) {
		type choice struct{ Name, Detail, Path string }
		choices := []choice{}
		for _, p := range familyPeople {
			path := "/auth/callback/github?" + url.Values{"state": {r.URL.Query().Get("state")}, "code": {p.Code}}.Encode()
			choices = append(choices, choice{p.Name, p.Detail, path})
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'")
		familyChooser.Execute(w, choices)
	})
	mux.HandleFunc("GET /{$}", func(w http.ResponseWriter, r *http.Request) {
		if r.URL.RawQuery == "" {
			http.Redirect(w, r, "/?view=family", http.StatusSeeOther)
			return
		}
		api.ServeHTTP(w, r)
	})
	mux.Handle("/", api)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Host != u.Host || (r.Header.Get("Origin") != "" && r.Header.Get("Origin") != origin) {
			http.Error(w, "Forbidden", 403)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Referrer-Policy", "no-referrer")
		mux.ServeHTTP(w, r)
	})
}

var familyChooser = template.Must(template.New("family").Parse(`<!doctype html>
<html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Monee · 模拟登录</title>
<style>
*{box-sizing:border-box}body{margin:0;background:#f5f7f2;color:#173e34;font:16px/1.55 -apple-system,BlinkMacSystemFont,"PingFang SC",sans-serif}
main{max-width:480px;margin:auto;padding:clamp(32px,9vh,100px) 22px}header{display:flex;align-items:center;gap:12px;font-weight:750;font-size:24px}
small{color:#87622e;background:#fff1d3;padding:4px 10px;font-size:12px;border-radius:20px}h1{font-size:26px;margin:36px 0 16px}
a{display:flex;align-items:center;color:inherit;text-decoration:none;background:#fff;padding:18px 20px;border:1px solid #e0e8df;border-radius:18px;margin:12px 0;gap:16px}
a:hover,a:focus{outline:2px solid #276a53}a:after{content:"›";margin-left:auto;font-size:24px}span{display:block;font-size:14px;color:#526b60}p{margin:24px 2px;color:#62756c;font-size:14px}
</style><main><header>monee <small>仅供本机测试</small></header><h1>选择模拟账号</h1>
{{range .}}<a href="{{.Path}}"><div><b>{{.Name}}</b><span>{{.Detail}}</span></div></a>{{end}}
<p>使用临时账本，无需真实账号。可在另一浏览器的独立窗口中选择不同成员。重启预览后数据会重置。</p></main></html>`))

func TestFamilyPreviewServer(t *testing.T) {
	if os.Getenv("MONEE_FAMILY_PREVIEW") != "1" {
		t.Skip("explicit preview only")
	}
	webDir := os.Getenv("MONEE_AUTH_UI_WEB_DIR")
	if webDir == "" {
		t.Fatal("missing Web build")
	}
	if _, err := os.Stat(filepath.Join(webDir, "index.html")); err != nil {
		t.Fatal(err)
	}
	listener, err := net.Listen("tcp", "127.0.0.1:4176")
	if err != nil {
		t.Fatal(err)
	}
	defer listener.Close()
	origin := "http://" + listener.Addr().String()
	server := &http.Server{Handler: familyPreview(t, origin, webDir), ReadHeaderTimeout: 5 * time.Second}
	defer server.Close()
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	done := make(chan error, 1)
	go func() { done <- server.Serve(listener) }()
	fmt.Println("Monee 模拟登录  " + origin + "/preview")
	select {
	case <-ctx.Done():
	case err := <-done:
		t.Fatal(err)
	}
}
