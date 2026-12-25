package web

import (
	"cmp"
	"fmt"
	"net/http"
	"net/url"
	"strconv"
	"strings"

	"github.com/depromeet/19th-team5-server/services/admin/internal/core"
)

const (
	// retentionDays is how long core keeps chat messages (policy LOB-06).
	retentionDays = 30

	defaultChatDays = 7
)

type chatData struct {
	From, To, MinDate, MaxDate string
	Author, Text, Deleted      string
	Error                      string
	Rows                       []chatRow
	Pager                      pager
	// Filtered reports whether the operator changed the conditions.
	Filtered bool
}

type chatRow struct {
	*core.ChatMessage
	// Day is the heading above the first message of a day, or empty.
	Day string
	// Delete is nil if the message is already deleted.
	Delete *dialog
}

func (s *server) listChat(w http.ResponseWriter, r *http.Request, sess *session) error {
	return s.renderChat(w, r, sess, nil)
}

func (s *server) renderChat(w http.ResponseWriter, r *http.Request, sess *session, f *failure) error {
	q := r.URL.Query()
	terms := sess.search(q.Get("search"))
	d := chatData{
		From:    cmp.Or(q.Get("from"), today(-defaultChatDays)),
		To:      cmp.Or(q.Get("to"), today(0)),
		MinDate: today(-retentionDays),
		MaxDate: today(0),
		Author:  terms.author,
		Text:    terms.text,
		Deleted: q.Get("deleted"),

		Filtered: len(q) > 0,
	}
	query := core.ChatQuery{From: d.From, To: d.To, Author: d.Author, Text: d.Text, PageToken: q.Get("pageToken")}
	if deleted, err := strconv.ParseBool(d.Deleted); err == nil { // if NO error
		query.Deleted = &deleted
	}
	page, err := sess.operator.SearchChat(r.Context(), query)
	if d.Error, err = s.loadError(r.Context(), err); err != nil {
		return err
	}
	heading := dayHeadings()
	for _, m := range page.Items {
		row := chatRow{ChatMessage: m, Day: heading(m.SentAt)}
		if !m.Deleted {
			row.Delete = new(newDialog(deleteDialogID(m.MessageID), pageURL(r, fmt.Sprintf("/%d/delete", m.MessageID)), f))
		}
		d.Rows = append(d.Rows, row)
	}
	d.Pager = newPager(r, page.NextPageToken)
	s.render(w, sess, f.status(), "chat", view{Title: "월드 채팅", Menu: "/chat", Alert: f.alert(), Data: d})
	return nil
}

func (s *server) searchChat(w http.ResponseWriter, r *http.Request, sess *session) error {
	redirectToSearch(w, r, url.Values{
		"from":    {r.PostFormValue("from")},
		"to":      {r.PostFormValue("to")},
		"deleted": {r.PostFormValue("deleted")},
		"search":  {sess.addSearch(strings.TrimSpace(r.PostFormValue("author")), strings.TrimSpace(r.PostFormValue("text")))},
	})
	return nil
}

func (s *server) deleteChat(w http.ResponseWriter, r *http.Request, sess *session) error {
	id, err := pathID(r)
	if err != nil {
		return err
	}
	err = sess.operator.DeleteChat(r.Context(), id, multiline(r, "reason"))
	return s.finish(w, r, sess, err, deleteDialogID(id), "메시지를 삭제했습니다.", func(f *failure) error {
		return s.renderChat(w, r, sess, f)
	})
}
