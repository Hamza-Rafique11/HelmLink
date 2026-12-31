import { $ } from './util.js';
import { login, signup, loadState, isSignedIn, API_BASE } from './api.js';

let mode = 'signin';
let pending = null;

await loadState();
if (isSignedIn()) location.replace('app.html');

const serverBadge = $('#server-url');
if (serverBadge) serverBadge.textContent = API_BASE;

const form = $('#auth-form');
const err = $('#auth-error');

function setMode(next) {
  mode = next;
  const up = mode === 'signup';
  $('#form-title').textContent = up ? 'Create account' : 'Sign in';
  $('#form-sub').textContent = up ? 'Create an account on your self-hosted HelmLink server.' : 'Sign in to reach your encrypted devices.';
  $('#name-field').hidden = !up;
  $('#pw-hint').hidden = !up;
  form.password.autocomplete = up ? 'new-password' : 'current-password';
  $('#auth-submit').textContent = up ? 'Create account' : 'Sign in';
  const sw = $('#auth-switch');
  sw.replaceChildren(
    up ? 'Already have an account? ' : 'Need an account? ',
    Object.assign(document.createElement('button'), {
      className: 'link',
      type: 'button',
      textContent: up ? 'Sign in' : 'Create one',
      onclick: () => setMode(up ? 'signin' : 'signup'),
    }),
  );
  err.hidden = true;
  (up ? form.name : form.email).focus();
}

$('#to-signup').onclick = () => setMode('signup');
if (location.hash === '#signup') setMode('signup');
if (new URLSearchParams(location.search).has('deleted')) {
  $('#form-sub').textContent = 'Your account was permanently deleted.';
  history.replaceState(null, '', location.pathname);
}

function showError(el, message) {
  el.textContent = message;
  el.hidden = false;
}

form.addEventListener('submit', async (e) => {
  e.preventDefault();
  err.hidden = true;
  const email = form.email.value.trim();
  const password = form.password.value;
  if (!email || !email.includes('@')) return showError(err, 'Enter a valid email address.');
  if (mode === 'signup' && password.length < 10) return showError(err, 'Password must be at least 10 characters.');
  if (!password) return showError(err, 'Enter your password.');
  const btn = $('#auth-submit');
  btn.disabled = true;
  try {
    if (mode === 'signup') await signup(email, password, form.name.value.trim() || undefined);
    else await login(email, password);
    location.replace('app.html');
  } catch (e2) {
    if (e2.code === 'totp_required') {
      pending = { email, password };
      $('#step-credentials').hidden = true;
      $('#step-totp').hidden = false;
      $('#totp-form').totp.focus();
    } else {
      showError(err, e2.message);
    }
  } finally {
    btn.disabled = false;
  }
});

$('#totp-form').addEventListener('submit', async (e) => {
  e.preventDefault();
  const code = e.target.totp.value.trim();
  const terr = $('#totp-error');
  terr.hidden = true;
  if (!code) return showError(terr, 'Enter your 6-digit authenticator code.');
  try {
    await login(pending.email, pending.password, code);
    location.replace('app.html');
  } catch (e2) {
    showError(terr, e2.message);
  }
});

$('#totp-back').onclick = () => {
  pending = null;
  $('#step-totp').hidden = true;
  $('#step-credentials').hidden = false;
  form.password.value = '';
};
