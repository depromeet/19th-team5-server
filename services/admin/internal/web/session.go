package web

import (
	"crypto/rand"
	"maps"
	"net/http"
	"slices"
	"sync"
	"time"

	"github.com/depromeet/19th-team5-server/services/admin/internal/core"
)

const (
	// The __Host- prefix keeps other hosts under the same domain from planting
	// a cookie with this name.
	sessionCookieName = "__Host-admin_session"

	maxSearches = 10
)

// session is the state of one signed-in browser.
type session struct {
	id       string
	operator *core.Operator

	mu       sync.Mutex
	flash    string
	searches []search
}

// search holds search terms with personal data, which must not appear in URLs.
type search struct {
	id     string
	author string
	text   string
}

func (s *session) setFlash(message string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.flash = message
}

// takeFlash returns the message for the next page and forgets it.
func (s *session) takeFlash() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	message := s.flash
	s.flash = ""
	return message
}

// addSearch remembers search terms and returns their ID, or an empty string if
// there is no term. It forgets the oldest search beyond maxSearches.
func (s *session) addSearch(author, text string) string {
	if author == "" && text == "" {
		return ""
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if len(s.searches) == maxSearches {
		s.searches = slices.Delete(s.searches, 0, 1)
	}
	id := rand.Text()
	s.searches = append(s.searches, search{id: id, author: author, text: text})
	return id
}

// search returns the search with the given ID, or a search without terms if it
// is unknown.
func (s *session) search(id string) search {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, q := range s.searches {
		if q.id == id {
			return q
		}
	}
	return search{}
}

// sessionStore keeps sessions in memory. A restart signs every operator out.
type sessionStore struct {
	mu       sync.Mutex
	sessions map[string]*session
}

// create stores a session for o under a new ID and drops expired sessions.
func (st *sessionStore) create(o *core.Operator) *http.Cookie {
	st.mu.Lock()
	defer st.mu.Unlock()
	maps.DeleteFunc(st.sessions, func(_ string, s *session) bool { return s.expired() })
	id := rand.Text()
	st.sessions[id] = &session{id: id, operator: o}
	return sessionCookie(id, int(time.Until(o.Expires()).Seconds()))
}

// find returns the live session of r, or nil.
func (st *sessionStore) find(r *http.Request) *session {
	c, err := r.Cookie(sessionCookieName)
	if err != nil {
		return nil
	}
	st.mu.Lock()
	defer st.mu.Unlock()
	s := st.sessions[c.Value]
	if s == nil || s.expired() {
		delete(st.sessions, c.Value)
		return nil
	}
	return s
}

func (st *sessionStore) remove(s *session) {
	st.mu.Lock()
	defer st.mu.Unlock()
	delete(st.sessions, s.id)
}

func (s *session) expired() bool { return !time.Now().Before(s.operator.Expires()) }

func sessionCookie(value string, maxAge int) *http.Cookie {
	return &http.Cookie{
		Name:     sessionCookieName,
		Value:    value,
		Path:     "/",
		MaxAge:   maxAge,
		Secure:   true,
		HttpOnly: true,
		// Lax keeps the operator signed in when a link in a messenger opens a page.
		SameSite: http.SameSiteLaxMode,
	}
}
