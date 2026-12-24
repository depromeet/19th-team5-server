// Everything that works without a script is in the HTML: dialogs open with
// command="show-modal", and every change is a plain form.

// A dialog that comes back with an error.
document.querySelector('dialog[data-open]')?.showModal();

// Block a second submission. A page restored by the back button is stale.
document.addEventListener('submit', e => {
  for (const b of e.target.querySelectorAll('button')) b.disabled = true;
  if (e.submitter && e.target.closest('dialog')) e.submitter.textContent = '처리 중';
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
      n > max ? `${max.toLocaleString()}자까지 입력할 수 있습니다.` : el.value.trim() ? '' : '내용을 입력하세요.');
  };
  el.addEventListener('input', update);
  update();
}

for (const form of document.querySelectorAll('[data-balance]')) {
  const balance = Number(form.dataset.balance);
  const { type, count } = form.elements;
  const output = form.querySelector('output');
  const submit = form.querySelector('button:not([type])');
  const update = () => {
    const revoke = type.value === 'REVOKE';
    const after = balance + (revoke ? -1 : 1) * count.value;
    const tooMany = revoke && after < 0;
    const message = `최대 ${Math.max(balance, 0)}장까지 회수할 수 있습니다.`;
    count.setCustomValidity(tooMany ? message : '');
    output.textContent = tooMany ? message : `${after}장`;
    submit.textContent = revoke ? '면접권 회수' : '면접권 지급';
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
    if (confirm('입력한 내용을 버릴까요?')) location.assign('/notices');
    else e.preventDefault();
  });
}

for (const b of document.querySelectorAll('[data-copy]')) {
  b.addEventListener('click', async () => {
    await navigator.clipboard.writeText(b.dataset.copy);
    b.textContent = '복사됨';
  });
}
