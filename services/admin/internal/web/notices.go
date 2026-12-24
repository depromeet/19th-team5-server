package web

import (
	"cmp"
	"fmt"
	"math"
	"net/http"
	"slices"
	"time"

	"github.com/depromeet/19th-team5-server/services/admin/internal/core"
)

type noticesData struct {
	// Banner is the notice on the lobby banner now, or nil.
	Banner *core.Notice
	Create noticeDialog
	Rows   []noticeRow
	Error  string
}

type noticeRow struct {
	*core.Notice
	OnBanner bool
	Edit     noticeDialog
	Delete   noticeDeleteDialog
}

// noticeDialog edits a notice.
type noticeDialog struct {
	dialog
	Heading string
	Submit  string
	Input   core.NoticeInput
	// The banner after saving, by whether the notice is pinned. An empty title
	// means the edited notice itself.
	BannerIfPinned, BannerIfNot string
	// BannerUnknown reports that the other notices could not be loaded.
	BannerUnknown bool
}

type noticeDeleteDialog struct {
	dialog
	Notice   *core.Notice
	OnBanner bool
	// NextBanner is the title on the banner after deleting, or empty.
	NextBanner string
}

// bannerOf returns the notice that core puts on the banner: the latest pinned
// one, or the latest one if none is pinned.
func bannerOf(notices []*core.Notice) *core.Notice {
	if len(notices) == 0 {
		return nil
	}
	return slices.MaxFunc(notices, func(a, b *core.Notice) int {
		if a.Pinned != b.Pinned {
			if a.Pinned {
				return 1
			}
			return -1
		}
		return cmp.Or(a.CreatedAt.Compare(b.CreatedAt), cmp.Compare(a.ID, b.ID))
	})
}

func newNoticeDialog(id, action string, f *failure, edited *core.Notice, others []*core.Notice) noticeDialog {
	d := noticeDialog{
		dialog: newDialog(id, action, f),
		Input:  core.NoticeInput{Title: edited.Title, Content: edited.Content, Pinned: edited.Pinned},
	}
	if d.Open {
		d.Input = core.NoticeInput{Title: f.form.Get("title"), Content: f.form.Get("content"), Pinned: f.form.Has("pinned")}
	}
	bannerTitle := func(pinned bool) string {
		saved := &core.Notice{ID: edited.ID, CreatedAt: edited.CreatedAt, Pinned: pinned}
		if b := bannerOf(append(slices.Clone(others), saved)); b != saved {
			return b.Title
		}
		return ""
	}
	d.BannerIfPinned, d.BannerIfNot = bannerTitle(true), bannerTitle(false)
	return d
}

func (s *server) listNotices(w http.ResponseWriter, r *http.Request, sess *session) error {
	return s.renderNotices(w, r, sess, nil)
}

func (s *server) renderNotices(w http.ResponseWriter, r *http.Request, sess *session, f *failure) error {
	notices, err := sess.operator.Notices(r.Context())
	var d noticesData
	if d.Error, err = s.loadError(r.Context(), err); err != nil {
		return err
	}
	d.Banner = bannerOf(notices)
	d.Create = newNoticeDialog("new", pageURL(r, ""), f, &core.Notice{ID: math.MaxInt64, CreatedAt: time.Now()}, notices)
	d.Create.Heading, d.Create.Submit = "공지사항 등록", "등록하고 공개"
	d.Create.BannerUnknown = d.Error != ""
	for i, n := range notices {
		others := slices.Delete(slices.Clone(notices), i, i+1)
		path := fmt.Sprintf("/%d", n.ID)
		row := noticeRow{
			Notice:   n,
			OnBanner: n == d.Banner,
			Edit:     newNoticeDialog(editDialogID(n.ID), pageURL(r, path), f, n, others),
			Delete:   noticeDeleteDialog{dialog: newDialog(deleteDialogID(n.ID), pageURL(r, path+"/delete"), f), Notice: n, OnBanner: n == d.Banner},
		}
		row.Edit.Heading, row.Edit.Submit = "공지사항 수정", "수정 저장"
		if next := bannerOf(others); next != nil {
			row.Delete.NextBanner = next.Title
		}
		d.Rows = append(d.Rows, row)
	}
	s.render(w, sess, f.status(), "notices", view{Title: "공지사항 관리", Menu: "/notices", Alert: f.alert(), Data: d})
	return nil
}

func editDialogID(id int64) string   { return fmt.Sprintf("edit-%d", id) }
func deleteDialogID(id int64) string { return fmt.Sprintf("delete-%d", id) }

func noticeInput(r *http.Request) core.NoticeInput {
	return core.NoticeInput{
		Title:   r.PostFormValue("title"),
		Content: multiline(r, "content"),
		Pinned:  r.PostFormValue("pinned") != "",
	}
}

func (s *server) createNotice(w http.ResponseWriter, r *http.Request, sess *session) error {
	err := sess.operator.CreateNotice(r.Context(), noticeInput(r))
	return s.finishNotice(w, r, sess, err, "new", "공지사항을 등록했습니다.")
}

func (s *server) updateNotice(w http.ResponseWriter, r *http.Request, sess *session) error {
	id, err := pathID(r)
	if err != nil {
		return err
	}
	err = sess.operator.UpdateNotice(r.Context(), id, noticeInput(r))
	return s.finishNotice(w, r, sess, err, editDialogID(id), "공지사항을 저장했습니다.")
}

func (s *server) deleteNotice(w http.ResponseWriter, r *http.Request, sess *session) error {
	id, err := pathID(r)
	if err != nil {
		return err
	}
	err = sess.operator.DeleteNotice(r.Context(), id, multiline(r, "reason"))
	return s.finishNotice(w, r, sess, err, deleteDialogID(id), "공지사항을 삭제했습니다.")
}

func (s *server) finishNotice(w http.ResponseWriter, r *http.Request, sess *session, err error, dialog, done string) error {
	return s.finish(w, r, sess, err, dialog, done, func(f *failure) error {
		return s.renderNotices(w, r, sess, f)
	})
}
