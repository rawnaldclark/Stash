"""On the emulator: every Stash class and every search pattern is read, then the app is used: a stream, a download, playing
offline, in the background, every settings page. What it finds is printed; pictures and the log are kept."""
import os, re, subprocess, sys, time
import xml.etree.ElementTree as ET
P = os.environ.get('PKG', 'com.stash.app.debug')
os.makedirs('out', exist_ok=True)
results = {}


def adb(*a, raw=False, t=90):
    try:
        r = subprocess.run(['adb', *a], capture_output=True, timeout=t)
        r = r.stdout if raw else r.stdout + r.stderr
    except subprocess.TimeoutExpired:
        return b'' if raw else ''
    return r if raw else r.decode('utf-8', 'replace').replace('\r', '')


def sh(*a, **k): return adb('shell', *a, **k)
def say(*x): print(*x, flush=True)
def pid(): return sh('pidof', P).strip()
def crash_log(): return adb('logcat', '-d', '-b', 'crash')
def crashes(): return len(re.findall(r'FATAL EXCEPTION.*\n.*Process: ' + re.escape(P), crash_log()))
def key(k): sh('input', 'keyevent', str(k))
def tap(x, y, wait=3): sh('input', 'tap', str(x), str(y)); time.sleep(wait)


def shot(name):
    with open(f'out/{name}.png', 'wb') as f: f.write(adb('exec-out', 'screencap', '-p', raw=True))


def nodes(tries=3):
    for _ in range(tries):
        sh('rm', '-f', '/sdcard/w.xml')
        sh('uiautomator', 'dump', '/sdcard/w.xml', t=25)
        x = adb('exec-out', 'cat', '/sdcard/w.xml', raw=True).decode('utf-8', 'replace')
        try:
            root = ET.fromstring(x[x.index('<hierarchy'):x.rindex('</hierarchy>') + 12])
        except Exception:
            continue
        out = []
        for n in root.iter('node'):
            words = n.get('text') or n.get('content-desc') or ''
            b = list(map(int, re.findall(r'\d+', n.get('bounds') or '')))
            if words and len(b) == 4 and b[2] > b[0] and b[3] > b[1]: out.append((words, (b[0] + b[2]) // 2, (b[1] + b[3]) // 2))
        asks = [n for n in out if n[0].lower() in ('deny', 'don\u2019t allow', "don't allow")]
        if asks and not any('Stash' in n[0] for n in out):  # another app's question, such as the keyboard's about contacts
            say('  (not Stash:', out[0][0][:90], ')'); tap(*asks[0][1:], 2); continue
        return out
    return []


def click(*labels, wait=3, last=False, below=0):
    found = [n for n in nodes() if n[0] in labels and n[2] > below]
    if not found: return None
    w, x, y = found[-1 if last else 0]
    tap(x, y, wait)
    return w


def step(name):
    shot(name)
    say(f'[{name}] pid={pid()} crashes={crashes()} | ' + ' | '.join(w for w, _, _ in nodes(1)).replace('\n', ' ')[:420])


def playing():
    """(state, position in ms) of Stash's own media session; 3 = playing."""
    s = sh('dumpsys', 'media_session')
    for block in s.split('package=')[1:]:
        if block.startswith(P):
            m = re.search(r'state=PlaybackState \{state=(?:[A-Z_]+\()?(\d+)\)?, position=(-?\d+)', block)
            if m: return int(m.group(1)), int(m.group(2))
    return None, 0


def plays(what, wait):
    """Whether music really runs: playing, and further on after ten seconds."""
    end = time.time() + wait
    state = playing()
    while state[0] != 3 and time.time() < end:
        time.sleep(3); state = playing()
    time.sleep(10)
    later = playing()
    track = [l.strip()[:150] for l in sh('dumpsys', 'audio').split('\n') if 'AudioPlaybackConfiguration' in l and 'started' in l][:2]
    ok = later[0] == 3 and later[1] > state[1] + 4000
    results[what] = 'yes' if ok else f'NO ({state} then {later})'
    say(f'PLAYS {what}: {results[what]} | {state} then {later} | {track}')
    return ok


def tab(i, wait=4): tap(int(1080 * (0.1 + 0.2 * i)), 1920 - 126 - 90, wait)  # home, library, search, sync, settings


def mode(word):
    tab(4)
    for _ in range(3):
        if click('Playback'): break
        key(4); time.sleep(1); tab(4)
    got = click(word)
    time.sleep(2); shot(f'mode-{word}')
    key(4); time.sleep(2)
    say(f'mode {word}: {"tapped" if got else "NOT FOUND"}')


release = sh('getprop', 'ro.build.version.release').strip()
say('Android', release, sh('getprop', 'ro.product.cpu.abi').strip())
adb('push', 'stash.apk', '/data/local/tmp/stash.apk', t=300)
for f in ('start-check.jar', 'patterns.txt'): adb('push', f, '/data/local/tmp/' + f)
say(sh('CLASSPATH=/data/local/tmp/start-check.jar:/data/local/tmp/stash.apk app_process / StartCheck /data/local/tmp/stash.apk /data/local/tmp/patterns.txt', t=420)[:7000])
say('install:', sh('pm', 'install', '-r', '/data/local/tmp/stash.apk', t=300).strip()[-80:])
adb('logcat', '-G', '8M'); adb('logcat', '-c'); adb('logcat', '-b', 'crash', '-c')
sh('monkey', '-p', P, '-c', 'android.intent.category.LAUNCHER', '1')
time.sleep(30)
for _ in range(3):  # a permission Android asks for at the start
    if not click('ALLOW', 'Allow', 'While using the app'): break
step('1-start')
atstart = crashes()
if atstart:
    say(crash_log()[:1500]); say('\n'.join(re.findall(r'Caused by.*', crash_log())[:4]))
else:
    results['opens'] = 'yes'
    mode('Online')
    tab(2)
    field = [n for n in nodes() if 'Songs, artists' in n[0] or n[0].startswith('Search ')]
    tap(*(field[0][1:] if field else (540, 170)), 2)
    sh('input', 'text', 'johnny%scash%shurt'); key(66); time.sleep(15)
    step('2-search')
    songs = [n for n in nodes() if n[0] == 'Songs']
    hit = click('Hurt', wait=8, below=songs[0][2] if songs else 0)
    if not hit: tap(420, 881, 8); hit = 'by its place'
    say('tapped the song:', hit)
    shot('3-stream')
    if not plays('a stream from Search', 50): shot('3-stream-stuck')
    key(3); time.sleep(12)
    s1 = playing(); say('PLAYS in the background:', s1); results['in the background'] = 'yes' if s1[0] == 3 else f'NO {s1}'
    sh('cmd', 'statusbar', 'expand-notifications'); time.sleep(3); shot('4-notification'); sh('cmd', 'statusbar', 'collapse'); key(4)
    sh('monkey', '-p', P, '-c', 'android.intent.category.LAUNCHER', '1'); time.sleep(3)
    key(127); time.sleep(3)  # pause, so that the page is still
    bar = [n for n in nodes() if n[0] == 'Album art']
    if bar:
        tap(*bar[-1][1:], 5); step('5-now-playing')
        key(4); time.sleep(3)
    tab(2)
    got = click('Download', wait=3)
    if not got: tap(837, 463, 3); got = 'by its place'
    say('tapped Download:', got)
    for _ in range(3):
        if not click('ALLOW', 'Allow', 'While using the app'): break
    end, done = time.time() + 150, False
    while time.time() < end and not done:
        time.sleep(10)
        words = [w for w, _, _ in nodes(1)]
        done = any(w in ('Downloaded', 'In your library', 'Remove download', 'Play') or w.startswith('Downloaded') for w in words)
    step('6-downloaded')
    files = sh('run-as', P, 'find', '.', '-name', '*.flac', '-o', '-name', '*.opus', '-o', '-name', '*.m4a', '-o', '-name', '*.mp3', '-o', '-name', '*.webm').strip()
    more = sh('find', '/sdcard/Music', '/sdcard/Android/data/' + P, '-type', 'f').strip()
    say('files:', files[:400], '|', more[:400])
    mode('Offline')
    tab(1); step('7-library')
    songs = [n for n in nodes() if n[0] == 'Hurt']
    if songs:
        tap(*songs[0][1:], 5)
        plays('a downloaded song, offline', 25); shot('8-offline')
        key(127); time.sleep(2)
    else: results['a downloaded song, offline'] = 'NO (not in the library)'
    pages = 0
    for page in ('Playback', 'Audio & Quality', 'Add-ons', 'Accounts & Sync', 'Library & Storage', 'Appearance', 'About & Help'):
        tab(4)
        if not click(page):
            sh('input', 'swipe', '540', '1400', '540', '500', '400'); time.sleep(2)
            if not click(page): say('no page', page); continue
        step('9-' + re.sub(r'\W+', '-', page.lower())); pages += 1
        if page == 'Audio & Quality' and click('Play in your Tidal app', wait=4):
            shot('9-tidal'); key(4); time.sleep(2)
        if not pid(): break
        key(4); time.sleep(2)
        sh('input', 'swipe', '540', '700', '540', '1500', '300'); time.sleep(1)
    results['settings pages'] = str(pages) + ' of 7'
    tab(0); step('10-home'); tab(3); step('11-sync')
end = crashes()
log = adb('logcat', '-d', t=120)
open('out/log.txt', 'w').write(log)
if end and not atstart: say(crash_log()[:5000])
swallowed = sorted({re.sub(r'^.*?\b([\w.$]*(?:NoSuchMethodError|NoSuchFieldError|NoClassDefFoundError|VerifyError|AbstractMethodError|IncompatibleClassChangeError|PatternSyntaxException)[^\n]{0,220}).*$', r'\1', l)
                    for l in log.split('\n') if re.search(r'NoSuchMethodError|NoSuchFieldError|NoClassDefFoundError|VerifyError|AbstractMethodError|IncompatibleClassChangeError|PatternSyntaxException', l)})
say('MISSING ON THIS ANDROID (logged):', len(swallowed))
for l in swallowed[:25]: say('  ' + l[:260])
say('ANR:', len(re.findall(r'ANR in ' + re.escape(P), log)))
say(f'RESULT Android {release}: crashes {atstart} at the start, {end} in all, running {bool(pid())} | ' + ' | '.join(f'{k}: {v}' for k, v in results.items()))
sys.exit(0 if not end and pid() else 1)
