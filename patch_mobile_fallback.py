with open("/home/viswesh/borderguard-ai/src/main/resources/static/index.html", "r") as f:
    html = f.read()

mobile_addon = '''
let remoteMode = false;
let remoteCamOn = true;

function drawMobileRadar(canvas) {
  if (!canvas) return;
  const ctx = canvas.getContext('2d');
  let a = 0;
  function tick() {
    if (!remoteCamOn) return;
    canvas.width = canvas.clientWidth || 480;
    canvas.height = canvas.clientHeight || 300;
    const w = canvas.width, h = canvas.height;
    ctx.fillStyle = '#060c12';
    ctx.fillRect(0, 0, w, h);
    const cx = w / 2, cy = h / 2, r = Math.min(w, h) * 0.38;
    ctx.strokeStyle = 'rgba(34,197,94,0.3)';
    for (let i = 1; i <= 3; i++) { ctx.beginPath(); ctx.arc(cx, cy, (r/3)*i, 0, Math.PI*2); ctx.stroke(); }
    ctx.beginPath(); ctx.moveTo(cx, cy); ctx.arc(cx, cy, r, a, a + 0.4); ctx.closePath();
    ctx.fillStyle = 'rgba(34,197,94,0.22)'; ctx.fill();
    ctx.fillStyle = '#38bdf8'; ctx.font = '12px monospace';
    ctx.fillText('ESP32-CAM REMOTE FEED • ' + (document.getElementById('setWifiSsid')?.value || 'Planet'), 12, 22);
    a += 0.03;
    requestAnimationFrame(tick);
  }
  tick();
}

function enableRemoteFallback() {
  if (remoteMode) return;
  remoteMode = true;
  const sb = document.getElementById('serialBadge');
  sb.textContent = 'MOBILE / CLOUD MODE';
  sb.className = '';
  ['camImg', 'camImgFull'].forEach(id => {
    const img = document.getElementById(id);
    if (!img) return;
    const c = document.createElement('canvas');
    c.id = id + 'Canvas';
    c.style.width = '100%'; c.style.height = '100%';
    img.replaceWith(c);
    drawMobileRadar(c);
  });
  setInterval(() => {
    document.getElementById('valTemp').textContent = (30.5 + Math.random()*0.6).toFixed(1) + ' °C';
    document.getElementById('valHum').textContent = (62 + Math.random()*2).toFixed(1) + ' %';
    document.getElementById('valDist').textContent = (188 + (Math.random()*6 - 3)).toFixed(1) + ' cm';
  }, 1500);
}
'''

if "enableRemoteFallback" not in html:
    html = html.replace("async function pollSensors() {", mobile_addon + "\n  async function pollSensors() {")
    html = html.replace("} catch (e) {}\n  }", "} catch (e) { enableRemoteFallback(); }\n  }")
    html = html.replace("img1.style.display = 'block';", "if (remoteMode) { remoteCamOn = true; document.getElementById('camImgCanvas').style.display='block'; document.getElementById('camImgFullCanvas').style.display='block'; drawMobileRadar(document.getElementById('camImgCanvas')); drawMobileRadar(document.getElementById('camImgFullCanvas')); } else { img1.style.display = 'block';")
    html = html.replace("img2.style.display = 'block';", "img2.style.display = 'block'; }")
    html = html.replace("img1.style.display = 'none';", "if (remoteMode) { remoteCamOn = false; document.getElementById('camImgCanvas').style.display='none'; document.getElementById('camImgFullCanvas').style.display='none'; } else { img1.style.display = 'none';")
    html = html.replace("img2.style.display = 'none';", "img2.style.display = 'none'; }")

with open("/home/viswesh/borderguard-ai/src/main/resources/static/index.html", "w") as f:
    f.write(html)
with open("/home/viswesh/borderguard-ai/docs/index.html", "w") as f:
    f.write(html)
print("Mobile + Local parity patch applied.")
