//go:build e2e

// Package e2e runs the admin server against a real core with its seed data. It
// leaves audit logs behind, so run it on a local Compose only.
package e2e

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"html"
	"io"
	"net/http"
	"net/http/cookiejar"
	"net/url"
	"os"
	"regexp"
	"strings"
	"testing"
	"time"
)

var baseURL = cmp.Or(os.Getenv("E2E_ADMIN_URL"), "http://localhost:8082")

// browser walks through the pages one after another. It does nothing after the
// first err, since every step needs the ones before it.
type browser struct {
	client  *http.Client
	request string
	page    string
	err     error
	missing error // the parts that contains did not find
}

// get opens the page at path.
func (b *browser) get(ctx context.Context, path string) {
	b.load(ctx, http.MethodGet, path, nil)
}

// post submits a form and opens the page that it redirects to.
func (b *browser) post(ctx context.Context, path string, form url.Values) {
	b.load(ctx, http.MethodPost, path, form)
}

func (b *browser) load(ctx context.Context, method, path string, form url.Values) {
	if b.err != nil {
		return
	}
	b.request = method + " " + path
	req, err := http.NewRequestWithContext(ctx, method, baseURL+path, strings.NewReader(form.Encode()))
	if err != nil {
		b.err = err
		return
	}
	if method == http.MethodPost {
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	}
	resp, err := b.client.Do(req)
	if err != nil {
		b.err = err
		return
	}
	// The page is already read, so a failed close loses nothing.
	defer func() { _ = resp.Body.Close() }()
	body, err := io.ReadAll(resp.Body)
	if err != nil {
		b.err = fmt.Errorf("%s: read page: %w", b.request, err)
		return
	}
	b.page = html.UnescapeString(string(body))
	if resp.StatusCode != http.StatusOK || strings.Contains(b.page, `role="alert"`) {
		b.err = fmt.Errorf("%s = %d:\n%s", b.request, resp.StatusCode, b.page)
	}
}

// find returns the first group of the pattern in the page.
func (b *browser) find(pattern string) string {
	if b.err != nil {
		return ""
	}
	m := regexp.MustCompile(pattern).FindStringSubmatch(b.page)
	if m == nil {
		b.err = fmt.Errorf("%s has no %s in:\n%s", b.request, pattern, b.page)
		return ""
	}
	return m[1]
}

// contains checks that every part is in the page.
func (b *browser) contains(parts ...string) {
	for _, part := range parts {
		if b.err == nil && !strings.Contains(b.page, part) {
			b.missing = errors.Join(b.missing, fmt.Errorf("%s has no %q in:\n%s", b.request, part, b.page))
		}
	}
}

func TestAdmin(t *testing.T) {
	jar, err := cookiejar.New(nil)
	if err != nil {
		t.Fatal(err)
	}
	ctx := t.Context()
	b := &browser{client: &http.Client{Jar: jar, Timeout: time.Minute}}
	mark := fmt.Sprintf("E2E %d", time.Now().UnixMilli())

	b.post(ctx, "/login", url.Values{
		"email":    {"admin1@moing.test"},
		"password": {cmp.Or(os.Getenv("E2E_SEED_PASSWORD"), "1234")},
	})
	b.get(ctx, "/rooms?date="+b.find(`name="date" value="([^"]+)"`))
	b.get(ctx, b.find(`href="(/rooms/\d+)"`))
	b.contains("면접 시각")
	b.post(ctx, "/rooms", url.Values{
		"day": {time.Now().AddDate(0, 0, 7).Format("2006-01-02")}, "hour": {"19"}, "title": {mark}, "interviewees": {"2"}, "interviewers": {"2"},
	})
	b.contains("면접방을 만들었습니다.", mark)
	b.post(ctx, b.find(`action="(/rooms/\d+/cancel)"`), url.Values{"reason": {mark}})
	b.contains("면접방을 취소했습니다.")
	b.get(ctx, "/chat")
	b.contains("메시지 내용")

	b.post(ctx, "/notices", url.Values{"title": {mark}, "content": {"본문\r\n두 줄"}})
	notice := b.find(`commandfor="edit-(\d+)" aria-label="` + mark + ` 수정"`)
	b.post(ctx, "/notices/"+notice, url.Values{"title": {mark + " 수정"}, "content": {"본문"}})
	b.contains("공지를 수정했습니다.")
	b.post(ctx, "/notices/"+notice+"/delete", url.Values{"reason": {mark}})
	b.contains("공지를 삭제했습니다.")

	b.post(ctx, "/members/search", url.Values{"query": {"user1@moing.test"}})
	member := b.find(`href="(/members/\d+)"`)
	b.get(ctx, member)
	balance := b.find(`data-balance="(\d+)"`)
	for _, change := range []string{"GRANT", "REVOKE"} {
		b.post(ctx, member+"/adjust-tickets?tab=tickets", url.Values{
			"requestId": {b.find(`name="requestId" value="([^"]+)"`)},
			"type":      {change}, "count": {"2"}, "reason": {mark},
		})
	}
	b.contains("면접권 2장을 회수했습니다.", `data-balance="`+balance+`"`, "+2</td>")
	b.get(ctx, member+"?tab=admin-actions")
	b.contains(mark)
	b.get(ctx, member)
	b.contains("예약 이력")

	b.get(ctx, "/audit-logs")
	b.contains("면접권 회수", "면접권 지급", "공지사항 삭제", "공지사항 수정", "공지사항 등록", mark)

	b.post(ctx, "/logout", nil)
	b.get(ctx, "/rooms")
	b.contains(`action="/login"`)

	if err := errors.Join(b.missing, b.err); err != nil {
		t.Error(err)
	}
}
