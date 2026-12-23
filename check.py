"""Starts Stash on the emulator: the old build must close, the new one must stay, open its pages and play a song."""
import glob, os, re, subprocess, sys, time
import xml.etree.ElementTree as ET
P = 'com.stash.app.debug'
os.makedirs('out', exist_ok=True)


def adb(*a, raw=False, t=90):
    try:
        r = subprocess.run(['adb', *a], capture_output=True, timeout=t).stdout
    except subprocess.TimeoutExpired:
        return b'' if raw else ''
    return r if raw else r.decode('utf-8', 'replace').replace('\r', '')


def pid(): return adb('shell', 'pidof', P).strip()
def crashes(): return len(re.findall('FATAL EXCEPTION', adb('logcat', '-d', '-b', 'crash')))
def shot(name): open(f'out/{name}.png', 'wb').write(adb('exec-out', 'screencap', '-p', raw=True))


def nodes():
    adb('shell', 'uiautomator', 'dump', '/sdcard/w.xml')
    x = adb('exec-out', 'cat', '/sdcard/w.xml')
    try:
        root = ET.fromstring(x[x.index('<?xml'):] if '<?xml' in x else x)
    except Exception:
        return []
    out = []
    for n in root.iter('node'):
        words = n.get('text') or n.get('content-desc') or ''
        b = list(map(int, re.findall(r'\d+', n.get('bounds') or '')))
        if words and len(b) == 4: out.append((words, (b[0] + b[2]) // 2, (b[1] + b[3]) // 2))
    return out


def tap(*labels, exact=True):
    for w, x, y in nodes():
        for l in labels:
            if (w == l) if exact else (l.lower() in w.lower()):
                adb('shell', 'input', 'tap', str(x), str(y)); time.sleep(3)
                return w
    return None


def step(name):
    shot(name)
    words = [w for w, _, _ in nodes()]
    print(f'[{name}] pid={pid()} crashes={crashes()} | ' + ' | '.join(words)[:700], flush=True)


def start(which):
    apk = glob.glob(f'{which}/**/*.apk', recursive=True)[0]
    adb('uninstall', P)
    print(which, adb('install', apk, t=240).strip()[-60:], flush=True)
    adb('logcat', '-c'); adb('logcat', '-b', 'crash', '-c')
    adb('shell', 'monkey', '-p', P, '-c', 'android.intent.category.LAUNCHER', '1')
    time.sleep(30)
    step(f'{which}-start')
    n = crashes()
    if n: print(adb('logcat', '-d', '-b', 'crash')[:1800], flush=True)
    return n


print('Android', adb('shell', 'getprop', 'ro.build.version.release').strip(), adb('shell', 'getprop', 'ro.product.cpu.abi').strip(), flush=True)
old = start('old'); open('out/old.log', 'w').write(adb('logcat', '-d'))
new = start('new')
w, h = 1080, 1920
for i in range(6):  # whatever a first start asks
    t = tap('Skip', 'Not now', 'Maybe later', 'Later', 'Start fresh', "I'm new here", 'Get started', 'Continue', 'Done', 'Got it', 'ALLOW', 'Allow')
    if not t: break
    step(f'new-first-{i}-after-{t.replace(" ", "-")[:14]}')
for i, name in enumerate(('home', 'library', 'search', 'sync', 'settings')):
    adb('shell', 'input', 'tap', str(int(w * (0.1 + 0.2 * i))), str(h - 126 - 90)); time.sleep(4)
    step(f'new-tab-{name}')
if tap('Audio & Quality'):
    step('new-audio')
    if tap('Play in your Tidal app'):
        step('new-tidal-page')
        adb('shell', 'input', 'keyevent', '4'); time.sleep(2)
    adb('shell', 'input', 'keyevent', '4'); time.sleep(2)
adb('shell', 'input', 'tap', str(w // 2), str(h - 126 - 90)); time.sleep(3)
adb('shell', 'input', 'tap', str(w // 2), '330'); time.sleep(2)
adb('shell', 'input', 'text', 'johnny%scash%shurt'); adb('shell', 'input', 'keyevent', '66'); time.sleep(12)
adb('shell', 'input', 'keyevent', '111'); time.sleep(2)
step('new-search')
hit = tap('Hurt')
time.sleep(25)
step('new-playing')
s = adb('shell', 'dumpsys', 'media_session')
i = s.find(P)
print('tapped:', hit, '| media session:', re.findall(r'state=PlaybackState \{state=\d+, position=\d+', s)[:3], flush=True)
time.sleep(10)
print('ten seconds later:', re.findall(r'state=PlaybackState \{state=\d+, position=\d+', adb('shell', 'dumpsys', 'media_session'))[:3], flush=True)
end = crashes()
open('out/new.log', 'w').write(adb('logcat', '-d'))
if end: print(adb('logcat', '-d', '-b', 'crash')[:3000], flush=True)
print(f'RESULT old closes: {old > 0} | new crashes at start: {new}, at the end: {end}, still running: {bool(pid())}', flush=True)
sys.exit(0 if old and not end and pid() else 1)
