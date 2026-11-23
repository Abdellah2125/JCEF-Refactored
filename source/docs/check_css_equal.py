import re, subprocess, sys
def norm(css):
    strs = []
    def keep(m):
        s = m.group(0)
        if s[0] == "'" and '"' not in s[1:-1]: s = '"' + s[1:-1] + '"'
        strs.append(s); return "\x00%d\x00" % (len(strs) - 1)
    css = re.sub(r'"(?:\\.|[^"\\])*"|\'(?:\\.|[^\'\\])*\'', keep, css)
    comments = [re.sub(r'\s+', ' ', c).strip() for c in re.findall(r'/\*.*?\*/', css, flags=re.S)]
    css = re.sub(r'/\*.*?\*/', '', css, flags=re.S)
    css = re.sub(r'\s+', ' ', css).strip().lower()
    css = re.sub(r' ?([{}:;,>~()]) ?', r'\1', css)
    css = css.replace(';}', '}')
    return css, comments, strs
def get_old(p): return subprocess.run(['git', 'show', 'before-css-format:' + p], capture_output=True, text=True, encoding='utf-8').stdout
bad = 0
for p in sys.argv[1:]:
    a, b = norm(get_old(p)), norm(open(p, encoding='utf-8').read())
    if a[0] != b[0] or a[1] != b[1] or [s.lower() for s in a[2]] != [s.lower() for s in b[2]]:
        bad += 1; print('MISMATCH', p)
print('files with mismatch:', bad)
