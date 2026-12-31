const P = window.helmlinkPrompt;
const text = document.getElementById('text');

function draw(list) {
  if (!list.length) {
    text.textContent = '';
    return;
  }
  const names = list.map((s) => s.name).join(', ');
  const verb = list.every((s) => s.mode === 'view') ? 'Viewed by' : 'Controlled by';
  const codes = list.filter((s) => s.linkCode).map((s) => s.linkCode).join(', ');
  text.textContent = codes ? `${verb} ${names} • Code ${codes}` : `${verb} ${names}`;
}

draw(await P.bannerInfo());
P.onBanner(draw);
document.getElementById('end').onclick = () => P.end(null);
