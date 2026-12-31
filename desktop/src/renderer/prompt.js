const P = window.helmlinkPrompt;
const info = await P.info();
const what = info.mode === 'view' ? 'view this screen' : 'view and control this computer';
document.getElementById('t').textContent = `${info.from.name} wants to connect`;
const d = document.getElementById('d');
let left = 40;
const draw = () => {
  d.textContent = `Verified device "${info.from.name}" wants to ${what}. Auto-declines in ${left}s.`;
};
draw();
setInterval(() => {
  left = Math.max(0, left - 1);
  draw();
}, 1000);
document.getElementById('yes').onclick = () => P.answer(true);
document.getElementById('no').onclick = () => P.answer(false);
document.addEventListener('keydown', (e) => {
  if (e.key === 'Escape') P.answer(false);
});
document.getElementById('no').focus();
