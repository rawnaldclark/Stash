"""On the emulator: every Stash class and every search pattern is read, then the app starts, opens its pages and plays a song."""
import os, re, subprocess, sys, time
import xml.etree.ElementTree as ET
P = 'com.stash.app.debug'
os.makedirs('out', exist_ok=True)


def adb(*a, raw=False, t=90):
    try:
        r = subprocess.run(['adb', *a], capture_output=True, timeout=t)
        r = r.stdout if raw else r.stdout + r.stderr
    except subprocess.TimeoutExpired:
        return b'' if raw else ''
    return r if raw else r.decode('utf-8', 'replace').replace('\r', '')


def say(*x): print(*x, flush=True)
def pid(): return adb('shell', 'pidof', P).strip()
def crash_log(): return adb('logcat', '-d', '-b', 'crash')
def crashes(): return len(re.findall(r'FATAL EXCEPTION.*\n.*Process: ' + re.escape(P), crash_log()))
def shot(name): open(f'out/{name}.png', 'wb').write(adb('exec-out', 'screencap', '-p', raw=True))


def nodes():
    adb('shell', 'uiautomator', 'dump', '/sdcard/w.xml')
    x = adb('exec-out', 'cat', '/sdcard/w.xml', raw=True).decode('utf-8', 'replace')
    try:
        root = ET.fromstring(x[x.index('<hierarchy'):x.rindex('</hierarchy>') + 12])
    except Exception:
        return []
    out = []
    for n in root.iter('node'):
        words = n.get('text') or n.get('content-desc') or ''
        b = list(map(int, re.findall(r'\d+', n.get('bounds') or '')))
        if words and len(b) == 4: out.append((words, (b[0] + b[2]) // 2, (b[1] + b[3]) // 2))
    return out


def tap(*labels, wait=3):
    for w, x, y in nodes():
        if w in labels:
            adb('shell', 'input', 'tap', str(x), str(y)); time.sleep(wait)
            return w
    return None


def step(name):
    shot(name)
    say(f'[{name}] pid={pid()} crashes={crashes()} | ' + ' | '.join(w for w, _, _ in nodes()).replace('\n', ' ')[:600])


say('Android', adb('shell', 'getprop', 'ro.build.version.release').strip(), adb('shell', 'getprop', 'ro.product.cpu.abi').strip())
adb('push', 'stash.apk', '/data/local/tmp/stash.apk', t=300)
for f in ('start-check.jar', 'patterns.txt'): adb('push', f, '/data/local/tmp/' + f)
say(adb('shell', 'CLASSPATH=/data/local/tmp/start-check.jar:/data/local/tmp/stash.apk app_process / StartCheck /data/local/tmp/stash.apk /data/local/tmp/patterns.txt', t=420)[:7000])
say('install:', adb('shell', 'pm', 'install', '-r', '-g', '/data/local/tmp/stash.apk', t=300).strip()[-80:])
adb('logcat', '-c'); adb('logcat', '-b', 'crash', '-c')
adb('shell', 'monkey', '-p', P, '-c', 'android.intent.category.LAUNCHER', '1')
time.sleep(30)
step('1-start')
atstart = crashes()
if atstart:
    say(crash_log()[:1500]); say(*re.findall(r'Caused by.*', crash_log())[:4], sep='\n')
else:
    w, h = 1080, 1920
    for i in range(6):  # whatever a first start asks
        t = tap('Skip', 'Not now', 'Maybe later', 'Later', 'Start fresh', "I'm new here", 'Get started', 'Continue', 'Done', 'Got it', 'ALLOW', 'Allow', 'Next')
        if not t: break
        step(f'2-first-{i}-after-{t.replace(" ", "-")[:14]}')
    for i, name in enumerate(('home', 'library', 'search', 'sync', 'settings')):
        adb('shell', 'input', 'tap', str(int(w * (0.1 + 0.2 * i))), str(h - 126 - 90)); time.sleep(4)
        step(f'3-tab-{name}')
    if tap('Audio & Quality'):
        step('4-audio')
        if tap('Play in your Tidal app'):
            step('5-tidal-page')
            adb('shell', 'input', 'keyevent', '4'); time.sleep(2)
        adb('shell', 'input', 'keyevent', '4'); time.sleep(2)
    adb('shell', 'input', 'tap', str(w // 2), str(h - 126 - 90)); time.sleep(3)
    field = [n for n in nodes() if 'Songs, artists' in n[0] or n[0].startswith('Search ')]
    adb('shell', 'input', 'tap', str(field[0][1] if field else w // 2), str(field[0][2] if field else 330)); time.sleep(2)
    adb('shell', 'input', 'text', 'johnny%scash%shurt'); adb('shell', 'input', 'keyevent', '66'); time.sleep(15)
    step('6-search')
    hit = tap('Hurt', wait=25)
    step('7-playing')
    look = lambda: re.findall(r'state=PlaybackState \{state=\d+, position=\d+', adb('shell', 'dumpsys', 'media_session'))[:2]
    say('tapped:', hit, '|', look()); time.sleep(10); say('ten seconds later:', look())
    step('8-end')
end = crashes()
open('out/log.txt', 'w').write(adb('logcat', '-d'))
if end and not atstart: say(crash_log()[:3500])
say(f'RESULT crashes at the start: {atstart}, at the end: {end}, still running: {bool(pid())}')
sys.exit(0 if not end and pid() else 1)
