with open("/home/viswesh/borderguard-ai/src/main/resources/static/index.html", "r") as f:
    html = f.read()

badge_html = '''<span class="pill" id="camWifiPill" title="ESP32-CAM Wi-Fi Link">
  <svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="#38bdf8" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round">
    <path d="M5 12.55a11 11 0 0 1 14.08 0"/><path d="M1.42 9a16 16 0 0 1 21.16 0"/>
    <path d="M8.53 16.11a6 6 0 0 1 6.95 0"/><circle cx="12" cy="20" r="1"/>
  </svg>
  <span id="camWifiLabel">ESP32-CAM: SCANNING WI-FI...</span>
</span>'''

if "camWifiPill" not in html:
    html = html.replace('<span class="pill" id="clock">', badge_html + '\n    <span class="pill" id="clock">')

cam_check_js = '''
async function checkCamLink() {
  try {
    const r = await fetch('/api/cam-status', { cache: 'no-store' });
    if (!r.ok) throw new Error();
    const c = await r.json();
    const lbl = document.getElementById('camWifiLabel');
    if (c.online) {
      lbl.textContent = `ESP32-CAM • ${c.ssid || 'Planet'} (${c.ip})`;
      document.getElementById('camOverlay').textContent = `CAM-01 • ${c.ip} • LIVE`;
    } else {
      lbl.textContent = `ESP32-CAM • SEARCHING (${c.ssid || 'Planet'})`;
    }
  } catch (e) {}
}
setInterval(checkCamLink, 3000);
checkCamLink();
'''

if "checkCamLink" not in html:
    html = html.replace('pollTelemetry();', cam_check_js + '\n  pollTelemetry();')

with open("/home/viswesh/borderguard-ai/src/main/resources/static/index.html", "w") as f:
    f.write(html)
with open("/home/viswesh/borderguard-ai/docs/index.html", "w") as f:
    f.write(html)
print("Updated index.html with ESP32-CAM Wi-Fi badge.")
