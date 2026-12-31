const COMMON = new Set(
  `
  password password1 password12 password123 password1234 passw0rd passw0rd1 p@ssw0rd p@ssword
  123456789 1234567890 12345678910 0123456789 9876543210 1111111111 0000000000 1234512345
  qwertyuiop qwerty1234 qwerty12345 qwerty123456 1q2w3e4r5t 1qaz2wsx3edc asdfghjkl zxcvbnm123
  iloveyou12 iloveyou123 letmein123 welcome123 welcome1234 trustno1234 sunshine12 princess12
  changeme123 administrator admin12345 admin123456 rootroot12 test123456 testtest12 secret1234
  abcdefghij abcd123456 abc1234567 aaaaaaaaaa password!! helmlink helmlink1 helmlink123
  `
    .trim()
    .split(/\s+/),
);

export function passwordProblem(password, { email = '', name = '' } = {}) {
  if (typeof password !== 'string' || password.length < 10) return 'Password must be at least 10 characters';
  if (password.length > 256) return 'Password is too long';
  const lower = password.toLowerCase();
  if (COMMON.has(lower)) return 'That password is too common. Use a unique passphrase.';
  if (/^(.)\1+$/.test(password)) return 'Avoid repeating a single character';
  if (/^(?:0123456789|1234567890|abcdefghij|qwertyuiop)/i.test(password) && new Set(lower).size < 8) {
    return 'Avoid keyboard or number sequences';
  }
  const local = String(email).split('@')[0].toLowerCase();
  if (local.length >= 4 && lower.includes(local)) return 'Do not include your email address in your password';
  const cleanName = String(name).toLowerCase().replace(/\s+/g, '');
  if (cleanName.length >= 4 && lower.replace(/\s+/g, '') === cleanName) return 'Do not use your name as your password';
  return null;
}
