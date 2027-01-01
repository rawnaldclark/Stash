# Runs on the GitHub machine after the tests: what failed and why, what tests printed on lines that begin with "SEE" or "RV-",
# and every class with its count. A compile error is shown instead when there is one.
import glob
import re
import xml.etree.ElementTree as ET

log = ''
try:
    log = open('gradle.log', encoding='utf-8', errors='replace').read()
except OSError:
    pass
errors = [l for l in log.splitlines() if l.startswith('e: ') or l.startswith('ERROR:')]
if errors:
    print('== DOES NOT COMPILE')
    for l in errors[:40]:
        print(l[:400])

classes, bad, seen = [], [], []
total = failed = skipped = 0
for f in sorted(glob.glob('**/build/test-results/**/TEST-*.xml', recursive=True)):
    try:
        r = ET.parse(f).getroot()
    except ET.ParseError:
        print('unreadable', f)
        continue
    name = r.get('name').split('.')[-1]
    n, x, s = int(r.get('tests')), int(r.get('failures')) + int(r.get('errors')), int(r.get('skipped'))
    total, failed, skipped = total + n, failed + x, skipped + s
    classes.append(f'{name} {n}' + (f' FAILED {x}' if x else '') + (f' skipped {s}' if s else '') + f' ({float(r.get("time")):.0f}s)')
    for t in r.findall('testcase'):
        why = t.find('failure')
        if why is None:
            why = t.find('error')
        if why is not None:
            lines = [l.strip() for l in (why.text or '').splitlines() if l.strip()]
            at = [l for l in lines if name in l]
            bad.append(f'FAILED {name} > {t.get("name")}\n    ' + ' | '.join(lines[:7])[:700] + ('\n    ' + at[0][:200] if at else ''))
    out = r.find('system-out')
    for l in (out.text or '').splitlines() if out is not None else []:
        if re.match(r'\s*(SEE|RV-)', l):
            seen.append(f'{name}: {l.strip()[:900]}')

print(f'== {total} tests, {failed} failed, {skipped} skipped')
for b in bad:
    print(b)
if seen:
    print('== printed')
    print('\n'.join(seen[:400]))
print('== classes')
print('\n'.join(classes))
if not classes and not errors:
    print('== no test ran; the end of the log')
    print('\n'.join(log.splitlines()[-60:]))
