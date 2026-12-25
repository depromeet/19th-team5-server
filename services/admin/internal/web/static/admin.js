// Everything that works without a script is in the HTML: dialogs open with
// command="show-modal", and every change is a plain form.

// A dialog that comes back with an error.
document.querySelector('dialog[data-open]')?.showModal();

// Dismiss toast on click.
for (const toast of document.querySelectorAll('.toast')) {
  toast.addEventListener('click', () => toast.remove());
}

// Block a second submission. A page restored by the back button is stale.
document.addEventListener('submit', e => {
  for (const b of e.target.querySelectorAll('button')) b.disabled = true;
  if (e.submitter && e.target.closest('dialog')) e.submitter.textContent = '처리 중...';
});
addEventListener('pageshow', e => { if (e.persisted) location.reload(); });

for (const el of document.querySelectorAll('[data-autosubmit]')) {
  // Typing a date by key makes a valid value at every digit, so wait for the
  // field to lose focus. Enter submits by itself.
  let typing = false, pending = false;
  el.addEventListener('keydown', e => { typing = e.target.type === 'date'; });
  el.addEventListener('pointerdown', () => { typing = false; });
  const submit = () => (el.form ?? el).requestSubmit();
  el.addEventListener('change', () => { if (typing) pending = true; else submit(); });
  el.addEventListener('focusout', () => { if (pending) { pending = false; submit(); } });
}

// Count characters as core does: by what the reader sees, not by code unit.
const segmenter = new Intl.Segmenter('ko', { granularity: 'grapheme' });
for (const el of document.querySelectorAll('[data-max]')) {
  const max = Number(el.dataset.max);
  const counter = document.querySelector(`[data-count="${el.id}"]`);
  const update = () => {
    const n = [...segmenter.segment(el.value)].length;
    counter.textContent = `${n.toLocaleString()}/${max.toLocaleString()}`;
    el.setCustomValidity(
      n > max ? `최대 ${max.toLocaleString()}자까지 입력할 수 있습니다.` : el.value.trim() || !el.required ? '' : '내용을 입력해 주세요.');
  };
  el.addEventListener('input', update);
  update();
}

for (const form of document.querySelectorAll('[data-balance]')) {
  const balance = Number(form.dataset.balance);
  const { type, count } = form.elements;
  const output = form.querySelector('output');
  const preview = output.closest('dd');
  const from = preview.querySelector('[data-from]');
  const submit = form.querySelector('button:not([type])');
  const dec = form.querySelector('[data-step="-1"]');
  const inc = form.querySelector('[data-step="1"]');
  const update = () => {
    const revoke = type.value === 'REVOKE';
    const n = Number(count.value);
    const valid = count.value !== '' && Number.isInteger(n) && n >= 1 && n <= 10;
    const after = balance + (revoke ? -1 : 1) * n;
    const tooMany = revoke && valid && after < 0;
    const message = balance <= 0
      ? '회수할 면접권이 없습니다.'
      : `현재 보유한 ${balance}장까지만 회수할 수 있습니다.`;
    count.setCustomValidity(tooMany ? message : '');
    preview.classList.toggle('err', tooMany);
    if (from) from.hidden = tooMany;
    output.textContent = !valid ? '-' : tooMany ? message : `${after}장`;
    submit.textContent = revoke ? '면접권 회수' : '면접권 지급';
    if (dec) dec.disabled = !valid || n <= 1;
    if (inc) inc.disabled = !valid || n >= 10;
  };
  for (const b of form.querySelectorAll('[data-step]')) {
    b.addEventListener('click', () => { count.stepUp(Number(b.dataset.step)); update(); });
  }
  form.addEventListener('input', update);
  update();
}

// Only hours whose booking is still open can be chosen, by Korean time.
for (const form of document.querySelectorAll('[data-slots]')) {
  const { day, hour, title, schedule } = form.elements;
  const update = () => {
    const onDemand = schedule.value === 'ON_DEMAND';
    for (const el of form.querySelectorAll('[data-regular]')) el.hidden = el.disabled = onDemand;
    form.classList.toggle('other-day', day.value !== form.dataset.slots);
    let chosen = '';
    for (const el of hour) {
      el.disabled = Date.parse(`${day.value}T${el.value}:00:00+09:00`) - 3600_000 <= Date.now();
      if (el.disabled) el.checked = false;
      if (el.checked) chosen = el.value;
    }
    if (title) {
      title.placeholder = onDemand
        ? "비워 두면 '시연 면접'으로 자동 입력"
        : chosen
        ? `비워 두면 '인성 면접 ${chosen}:00'으로 자동 입력`
        : "비워 두면 '인성 면접 HH:00'으로 자동 입력";
    }
  };
  form.addEventListener('input', update);
  update();
}

for (const dialog of document.querySelectorAll('[data-confirm-close]')) {
  dialog.addEventListener('cancel', e => {
    const changed = [...dialog.querySelectorAll('[name]')].some(el =>
      el.type === 'checkbox' ? el.checked !== el.defaultChecked : el.value !== el.defaultValue);
    if (!changed && !('open' in dialog.dataset)) return;
    // Loading the page again is what discards the input.
    if (confirm('작성 중인 내용이 저장되지 않았습니다. 창을 닫을까요?')) location.assign('/notices');
    else e.preventDefault();
  });
}

// Expand long notice bodies without opening the edit modal.
for (const notice of document.querySelectorAll('.notice')) {
  const p = notice.querySelector('p');
  const meta = notice.querySelector('.notice-meta');
  if (!p || !meta || p.scrollHeight <= p.clientHeight + 1) continue;
  const btn = document.createElement('button');
  btn.type = 'button';
  btn.className = 'notice-more';
  btn.textContent = '더 보기';
  btn.addEventListener('click', () => {
    const open = notice.classList.toggle('expanded');
    btn.textContent = open ? '접기' : '더 보기';
  });
  meta.append(btn);
}

for (const b of document.querySelectorAll('[data-copy]')) {
  b.addEventListener('click', async () => {
    await navigator.clipboard.writeText(b.dataset.copy);
    b.classList.add('done');
    const prev = b.title;
    b.title = '복사됨';
    setTimeout(() => { b.classList.remove('done'); b.title = prev; }, 1500);
  });
}

// "/" moves to the search field unless the operator is typing.
document.addEventListener('keydown', e => {
  if (e.key !== '/' || e.target.matches('input, textarea, select') || document.querySelector('dialog[open]')) return;
  const field = [...document.querySelectorAll('[data-search]')].findLast(el => el.checkVisibility());
  if (!field) return;
  e.preventDefault();
  field.select();
});
