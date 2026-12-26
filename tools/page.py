#!/usr/bin/env python3
"""Tests and publishes the notes page (app/src/main/assets/viewer) without a release of the app.

  tools/page.py login      asks for the WebDAV server and keeps the login in this computer's keyring
  tools/page.py test       tries the page in Chrome and Firefox, and the upload, on a throwaway server
  tools/page.py publish    tests, numbers and commits the page, and uploads it to the server signed in to

Only the folder xnotes-view on the server is ever written to. The page is numbered by date in viewer/VERSION, apart from
the app's builds: the app puts its own copy on a server only where there is none or an older one.
"""
import base64, datetime, getpass, hashlib, http.client, http.server, json, os, pathlib, queue, re, shutil, signal, subprocess, sys, tempfile, threading, time
import urllib.error, urllib.parse, urllib.request, uuid
import xml.etree.ElementTree as ET

REPO = pathlib.Path(__file__).resolve().parent.parent
VIEWER = REPO / "app/src/main/assets/viewer"
VERSION = VIEWER / "VERSION"
# As NotesPage.FILES has them; index.html goes last.
FILES = ["index.html", "pdf.js", "pdf.worker.js", "openjpeg.wasm", "jbig2.wasm", "LICENSES.txt"]
VIEW, PART = "xnotes-view", "xnotes-view/.xnotes-part-page"
NS = "https://github.com/shardulvs/xnotes-android/sync"
KEY = ["app", "xnotes-dav-page"]


def stop(why):
    sys.exit(f"STOPPED: {why}")


class Dav:
    def __init__(self, url, user, password):
        self.url = url.rstrip("/") + "/"
        self.auth = "Basic " + base64.b64encode(f"{user}:{password}".encode()).decode()

    def call(self, method, path, data=None, ok=(200, 201, 204, 207), **headers):
        """The answer's body, or None for a 404."""
        class Stay(urllib.request.HTTPRedirectHandler):
            # A redirect would carry the password somewhere nobody named.
            def redirect_request(self, *a): return None
        req = urllib.request.Request(self.url + urllib.parse.quote(path), data=data, method=method,
                                     headers={"Authorization": self.auth, **{k.replace("_", "-"): v for k, v in headers.items()}})
        try:
            with urllib.request.build_opener(Stay).open(req, timeout=60) as r:
                code, body = r.status, r.read()
        except urllib.error.HTTPError as e:
            if e.code == 404: return None
            code, body = e.code, b""
        except OSError as e:
            stop(f"the server cannot be reached ({getattr(e, 'reason', e)})")
        if code not in ok: stop(f"the server answered {code} to {method} {path or '/'}")
        return body

    def mark_of(self, path):
        """The property saying what put the file there: None without a file, "" without the property."""
        body = self.call("PROPFIND", path, f'<?xml version="1.0"?><propfind xmlns="DAV:" xmlns:x="{NS}"><prop><x:of/></prop></propfind>'.encode(), Depth="0")
        if body is None: return None
        return next((e.text or "" for e in ET.fromstring(body).iter(f"{{{NS}}}of")), "")

    def names(self, folder):
        body = self.call("PROPFIND", folder, Depth="1")
        return [urllib.parse.unquote(e.text.rstrip("/").split("/")[-1]) for e in ET.fromstring(body).iter("{DAV:}href")][1:] if body else []

    def mark(self, path, **props):
        said = "".join(f"<x:{k}>{v}</x:{k}>" for k, v in props.items())
        body = self.call("PROPPATCH", path, f'<?xml version="1.0"?><propertyupdate xmlns="DAV:" xmlns:x="{NS}"><set><prop>{said}</prop></set></propertyupdate>'.encode())
        if b" 200 " not in (body or b""): stop("the server keeps no properties")


def upload(dav, version):
    """Puts the page on the server, whole, unless what is there is as new or somebody else's. Says whether it did."""
    there = dav.mark_of(f"{VIEW}/index.html")
    if there is not None:
        said = there.split(" ")
        if len(said) != 3 or said[0] != "page": stop(f"{VIEW}/index.html on the server was not put there by xnotes")
        if int(said[1]) >= version: return False
    dav.call("MKCOL", f"{VIEW}/", ok=(201, 405))
    digest = hashlib.md5(b"".join((VIEWER / f).read_bytes() for f in FILES)).hexdigest()
    for f in FILES[1:]:
        data = (VIEWER / f).read_bytes()
        if dav.call("GET", f"{VIEW}/{f}") != data: dav.call("PUT", f"{VIEW}/{f}", data)
    dav.call("PUT", PART, (VIEWER / FILES[0]).read_bytes())
    dav.mark(PART, of=f"page {version} {digest}")
    dav.call("MOVE", PART, Destination=dav.url + f"{VIEW}/index.html", Overwrite="T")
    for f in FILES:
        if dav.call("GET", f"{VIEW}/{f}") != (VIEWER / f).read_bytes(): stop(f"{f} did not arrive as it was sent")
    return True


# --- the test ---

def pdf(pages, colour):
    """A PDF of [pages] A4 pages, each with a large square of [colour] in the middle."""
    objs = ["<</Type/Catalog/Pages 2 0 R>>", f"<</Type/Pages/Count {pages}/Kids[{' '.join(f'{4 + i} 0 R' for i in range(pages))}]>>"]
    draw = f"{colour} rg 150 270 300 300 re f"
    objs.append(f"<</Length {len(draw)}>>stream\n{draw}\nendstream")
    objs += ["<</Type/Page/Parent 2 0 R/MediaBox[0 0 595 842]/Contents 3 0 R/Resources<<>>>>"] * pages
    out, at = "%PDF-1.4\n", []
    for i, o in enumerate(objs, 1):
        at.append(len(out)); out += f"{i} 0 obj{o}endobj\n"
    xref = len(out)
    out += f"xref\n0 {len(objs) + 1}\n0000000000 65535 f \n" + "".join(f"{a:010} 00000 n \n" for a in at)
    return (out + f"trailer<</Size {len(objs) + 1}/Root 1 0 R>>\nstartxref\n{xref}\n%%EOF").encode()


RED, BLUE = "0.9 0.1 0.1", "0.1 0.1 0.9"


def seed(dav):
    """Notes as the app leaves them: with a PDF each, one still without, and one whose PDF is behind."""
    for d in ["xnotes", "xnotes-pdf"]: dav.call("DELETE", d + "/")
    for d in ["xnotes", "xnotes-pdf", "xnotes/Maths", "xnotes-pdf/Maths", "xnotes/Maths/Linear algebra", "xnotes-pdf/Maths/Linear algebra", "xnotes/Bin", "xnotes-pdf/Bin"]: dav.call("MKCOL", d + "/")
    for path, pages, md5 in [("Trip to Zürich #1 (50%+) & <b>.xnote", 1, "a"), ("Board.xcanvas", 1, "a"), ("Waiting.xnote", 0, "a"),
                             ("Maths/Behind.xnote", 3, "old"), ("Maths/Linear algebra/Week 2.xnote", 2, "a"), ("Maths/Linear algebra/Week 10.xnote", 1, "a"),
                             *[(f"Bin/{n}.xnote", 1, "a") for n in ("One & <i>", "Two", "Three", "Taken", "Stale", "Marked")]]:
        one = str(uuid.uuid4())
        dav.call("PUT", f"xnotes/{path}", path.encode()); dav.mark(f"xnotes/{path}", id=one, md5="a")
        if pages:
            to = "xnotes-pdf/" + path.rsplit(".", 1)[0] + ".pdf"
            # "Marked" was written on after it was made, so its size is not the one it says.
            dav.call("PUT", to, pdf(pages, RED) + (b"\n%x" if "Marked" in path else b"")); dav.mark(to, of=f"{one} {md5} {len(pdf(pages, RED))}")


CHECK = r"""
const bad = [], nap = t => new Promise(r => setTimeout(r, t))
const $ = s => document.querySelector(s), all = s => [...document.querySelectorAll(s)]
async function until(what, f) { for (let i = 0; i < 100; i++) { try { if (await f()) return true } catch {} await nap(100) } bad.push(what); return false }
const names = () => all('.note .name').map(e => e.textContent).sort().join('|')
const go = h => { location.hash = h }
const meta = n => all('.note').find(e => e.querySelector('.name').textContent === n)?.querySelector('.meta').textContent ?? ''
async function middle(img) { const c = document.createElement('canvas'); c.width = c.height = 1; const x = c.getContext('2d'); x.drawImage(img, img.naturalWidth / 2, img.naturalHeight / 2, 1, 1, 0, 0, 1, 1); return x.getImageData(0, 0, 1, 1).data }
addEventListener('error', e => bad.push('error: ' + e.message)); addEventListener('unhandledrejection', e => bad.push('error: ' + e.reason))
try {
  await until('home lists its notes', () => names() === 'Board|Trip to Zürich #1 (50%+) & <b>|Waiting')
  await until('home shows its folder with a count', () => all('.chip').map(e => e.textContent).join() === 'Bin6 notes,Maths3 notes')
  await until('a preview shows the page', async () => { const p = await middle(all('.note').find(e => e.textContent.startsWith('Trip')).querySelector('img')); return p[0] > 180 && p[1] < 90 })
  await until('a note without a PDF says so', () => meta('Waiting').startsWith('PDF on its way') && !all('a.note').some(a => a.textContent.startsWith('Waiting')))
  await until('a canvas says so', () => meta('Board').startsWith('Canvas'))
  go('#/Maths')
  await until('a folder lists its notes', () => names() === 'Behind' && $('.chip')?.textContent === 'Linear algebra2 notes')
  await until('pages are counted', () => meta('Behind').startsWith('3 pages'))
  await until('a PDF that is behind is marked', () => $('.late'))
  go('#/Maths/Linear%20algebra')
  await until('a folder in a folder', () => names() === 'Week 10|Week 2')
  $('#sort').value = 'name'; $('#sort').onchange()
  await until('names sort as numbers', () => all('.note .name').map(e => e.textContent).join() === 'Week 2,Week 10')
  $('#q').value = 'zürich'; $('#q').oninput()
  await until('search finds across folders', () => names().startsWith('Trip') && all('.note').length === 1)
  $('#q').value = ''; $('#q').oninput()
  go('#recent')
  await until('recent shows every note', () => all('.note').length === 12)
  go('#/Maths'); await until('back in the folder', () => names() === 'Behind')
  $('a.note').click()
  await until('a note opens', () => !$('#reader').hidden && $('#reader iframe').src.includes('/xnotes-pdf/Maths/Behind.pdf') && document.title.startsWith('Behind'))
  await until('the note is fetched', async () => (await (await fetch('/__opened')).text()) === 'yes')
  await fetch('/__change'); dispatchEvent(new Event('focus'))
  await until('a newer version is offered', () => !$('#newer').hidden)
  $('#newer').click(); await until('and taken', () => $('#newer').hidden)
  $('#r-back').click()
  await until('back leads to the folder', () => $('#reader').hidden && location.hash === '#/Maths' && names() === 'Behind')

  const worn = () => document.documentElement.dataset.theme, first = worn(), other = first === 'dark' ? 'light' : 'dark'
  $('#theme').click(); if (worn() !== other) bad.push('the theme does not switch')
  $('#theme').click(); if (worn() !== first) bad.push('the theme does not switch back')

  // Renaming and deleting.
  const cell = n => all('.cell').find(c => c.querySelector('.name').textContent === n)
  const press = (t, within = '#ask') => { const b = all(within + ' button').find(b => (b.textContent || b.title) === t); if (!b) throw new Error('no button ' + t); b.click() }
  const menu = (n, what) => { cell(n).querySelector('.more').click(); press(what, '#menu') }
  const head = () => $('#ask').open ? $('#ask h3').textContent : '', lines = () => all('#ask li').map(e => e.firstChild.textContent).sort().join('|')
  const list = async d => (await (await fetch('/__files?' + d)).json()).join('|')
  go('#/Bin'); await until('the bin folder', () => all('.note').length === 6)
  const name = async v => { $('#ask input').value = v; press('Rename'); await nap(500) }
  const dots = n => cell(n).querySelector('.more').click(), up = () => !$('#menu').hidden
  dots('Two'); if (!up() || all('#menu button').map(b => b.textContent).join() !== 'Rename,Delete') bad.push('the menu is not Rename and Delete')
  dots('Two'); if (up()) bad.push('the dots do not put their menu away')
  dots('Two'); if (!up()) bad.push('the menu does not come back')
  dots('Three'); if (!up()) bad.push('the menu does not move to another note')
  document.body.click(); if (up()) bad.push('a click elsewhere leaves the menu')
  const mark = new Image(); mark.src = $('link[rel=icon]').href
  await until('the icon draws', () => mark.complete && mark.naturalWidth > 0)
  menu('Two', 'Rename'); await until('rename asks', () => head() === 'Rename note' && $('#ask input').value === 'Two')
  for (const v of ['', '.hidden', 'a/b', 'a:b', 'TWO', 'taken']) { await name(v); if (!$('#ask').open || !$('#ask .wrong').textContent) bad.push('takes the name ' + v) }
  await name(' Zwölf #2 50%.xnote ')
  await until('the renamed note shows', () => !$('#ask').open && cell('Zwölf #2 50%') && !cell('Two'))
  await until('the note and its PDF are renamed', async () => (await list('Bin')) === 'xnotes-pdf/Bin/Marked.pdf|xnotes-pdf/Bin/One & <i>.pdf|xnotes-pdf/Bin/Stale.pdf|xnotes-pdf/Bin/Taken.pdf|xnotes-pdf/Bin/Three.pdf|xnotes-pdf/Bin/Zwölf #2 50%.pdf|xnotes/Bin/Marked.xnote|xnotes/Bin/One & <i>.xnote|xnotes/Bin/Stale.xnote|xnotes/Bin/Taken.xnote|xnotes/Bin/Three.xnote|xnotes/Bin/Zwölf #2 50%.xnote')

  const before = await list('Bin')
  menu('Three', 'Delete'); await until('one is asked about', () => head() === 'Delete 1 note?' && lines() === 'Three'); press('Cancel')
  await nap(200); menu('Three', 'Delete'); await until('and again', () => head() === 'Delete 1 note?'); press('Continue')
  await until('a second time', () => head() === 'Are you sure? 1 note will be deleted' && lines() === 'Three')
  if (!all('#ask button')[0].disabled) bad.push('the last button takes a double click')
  await nap(300); if (!$('#ask').open) bad.push('the second question went away by itself')
  press('Keep it'); await nap(300)
  if (await list('Bin') !== before) bad.push('something was deleted without a yes')

  for (const n of ['Three', 'One & <i>', 'Stale', 'Marked']) cell(n).querySelector('.pick').click()
  await until('the selection is counted', () => $('#picked b').textContent === '4 selected')
  cell('Taken').querySelector('a').click(); cell('Taken').querySelector('a').click(); await nap(100)
  if (location.hash !== '#/Bin' || !$('#reader').hidden) bad.push('a click while selecting opens the note')
  press('Delete', '#picked'); await until('all are counted and listed', () => head() === 'Delete 4 notes?' && lines() === 'Marked|One & <i>|Stale|Three')
  press('Continue'); await until('twice', () => head() === 'Are you sure? 4 notes will be deleted' && lines() === 'Marked|One & <i>|Stale|Three')
  await fetch('/__stale'); await nap(1000); press('Delete 4 notes')
  await until('the one changed meanwhile is kept and named', () => head() === '3 notes deleted, 1 kept' && lines() === 'Stale'); press('OK')
  await until('the others are gone from the page', () => names().includes('Stale|Taken|Zw') && !cell('Three') && $('#picked').hidden)
  await until('and from the server, but for the PDF written on', async () => (await list('Bin')) === 'xnotes-pdf/Bin/Marked.pdf|xnotes-pdf/Bin/Stale.pdf|xnotes-pdf/Bin/Taken.pdf|xnotes-pdf/Bin/Zwölf #2 50%.pdf|xnotes/Bin/Stale.xnote|xnotes/Bin/Taken.xnote|xnotes/Bin/Zwölf #2 50%.xnote')
  if (cell('Marked')?.querySelector('.more')) bad.push('a PDF without its note can be changed')
  cell('Taken').querySelector('.pick').click(); go('#/'); await nap(300); if (!$('#picked').hidden) bad.push('a selection outlives its folder')
} catch (e) { bad.push('error: ' + e.message) }
await fetch('/__result', { method: 'POST', body: JSON.stringify(bad) })
"""


def browse(name, command, dav):
    """Runs CHECK inside the page in one browser, through a proxy that signs in and adds the script. Returns what failed."""
    done, wrote, opened = queue.Queue(), [], []
    target = urllib.parse.urlsplit(dav.url)

    class Proxy(http.server.BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        def log_message(self, *a): pass
        def say(self, code, body, headers=()):
            self.send_response(code)
            for k, v in headers: self.send_header(k, v)
            self.send_header("Content-Length", str(len(body))); self.end_headers()
            try:
                if self.command != "HEAD": self.wfile.write(body)
            except (BrokenPipeError, ConnectionResetError):
                # A browser drops what it was fetching when a note is closed.
                self.close_connection = True
        def any(self):
            body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
            if self.path == "/__check.js": return self.say(200, CHECK.encode(), [("Content-Type", "text/javascript")])
            if self.path == "/__result": self.say(200, b""); return done.put(json.loads(body))
            if self.path == "/__opened": return self.say(200, b"yes" if opened else b"no")
            if self.path == "/__change":
                dav.call("PUT", "xnotes-pdf/Maths/Behind.pdf", pdf(4, BLUE)); return self.say(200, b"")
            if self.path == "/__stale":
                dav.call("PUT", "xnotes/Bin/Stale.xnote", b"written on since"); return self.say(200, b"")
            if self.path.startswith("/__files?"):
                at = urllib.parse.unquote(self.path.split("?")[1])
                return self.say(200, json.dumps(sorted(f"{top}/{at}/{n}" for top in ("xnotes", "xnotes-pdf") for n in dav.names(f"{top}/{at}/"))).encode())
            if self.command not in ("GET", "HEAD", "PROPFIND"): wrote.append((self.command, urllib.parse.unquote(self.path)))
            c = http.client.HTTPConnection(target.hostname, target.port, timeout=30)
            c.request(self.command, self.path, body, {**{k: v for k, v in self.headers.items() if k.lower() not in ("host", "accept-encoding")}, "Host": self.headers["Host"], "Authorization": dav.auth})
            r = c.getresponse(); data = r.read()
            # The viewer asks for a document or an iframe; the previews only ever fetch.
            if "/Behind.pdf" in self.path and self.headers.get("Sec-Fetch-Dest") in ("iframe", "document", "embed", "object") and r.status in (200, 206): opened.append(1)
            if self.path.endswith("/xnotes-view/"): data = data.replace(b"</body>", b'<script type="module" src="/__check.js"></script></body>')
            self.say(r.status, data, [(k, v) for k, v in r.getheaders() if k.lower() not in ("content-length", "transfer-encoding", "connection", "etag", "last-modified")])
            c.close()
        do_GET = do_HEAD = do_POST = do_PROPFIND = do_PUT = do_DELETE = do_MOVE = do_PROPPATCH = do_MKCOL = do_COPY = do_LOCK = do_UNLOCK = any

    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Proxy); srv.daemon_threads = True
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    profile = tempfile.mkdtemp(prefix="xnotes-page-")
    run = subprocess.Popen([a.replace("PROFILE", profile) for a in command] + [f"http://127.0.0.1:{srv.server_port}/webdav/{VIEW}/"],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, start_new_session=True)
    try:
        bad = done.get(timeout=75)
    except queue.Empty:
        bad = ["the page never finished"]
    finally:
        try: os.killpg(run.pid, signal.SIGTERM); run.wait(10)
        except (ProcessLookupError, subprocess.TimeoutExpired): pass
        srv.shutdown(); time.sleep(.3); shutil.rmtree(profile, ignore_errors=True)
    # Every change the page asked the server for, and nothing but what was chosen above.
    changes = sorted((m, p.split("/webdav/", 1)[1]) for m, p in wrote if m not in ("LOCK", "UNLOCK"))
    chosen = sorted([("MOVE", "xnotes/Bin/Two.xnote"), ("MOVE", "xnotes-pdf/Bin/Two.pdf")] + [("DELETE", f"xnotes/Bin/{n}.xnote") for n in ("Three", "One & <i>", "Marked")]
                    + [("DELETE", f"xnotes-pdf/Bin/{n}.pdf") for n in ("Three", "One & <i>")])
    if changes != chosen: bad.append(f"the page changed something else: {sorted(set(changes) ^ set(chosen))}")
    if sum(m == "LOCK" for m, _ in wrote) != 4 or sum(m == "UNLOCK" for m, _ in wrote) != 1: bad.append("a lock was not taken or given back")
    print(f"   {name}: {'passed' if not bad else 'FAILED: ' + '; '.join(bad)}")
    return bad


def test():
    browsers = {"Chrome": (["google-chrome-stable", "google-chrome", "chromium"], ["--headless=new", "--no-first-run", "--window-size=1300,900", "--user-data-dir=PROFILE"]),
                "Firefox": (["firefox"], ["--headless", "--no-remote", "--profile", "PROFILE"])}
    print("== testing on a throwaway server")
    subprocess.run(["docker", "build", "-q", "-t", "xnotes-davtest", REPO / "tools/davtest"], check=True, stdout=subprocess.DEVNULL)
    box = subprocess.run(["docker", "run", "-d", "--rm", "-p", "127.0.0.1::80", "xnotes-davtest"], check=True, capture_output=True, text=True).stdout.strip()
    try:
        port = subprocess.run(["docker", "port", box, "80/tcp"], check=True, capture_output=True, text=True).stdout.split(":")[-1].strip()
        for _ in range(40):
            try: urllib.request.urlopen(f"http://127.0.0.1:{port}/webdav/", timeout=2)
            except urllib.error.HTTPError: break
            except OSError: time.sleep(.25)
        bad = []
        dav = Dav(f"http://127.0.0.1:{port}/webdav", "test", "secret")
        if not upload(dav, 2): bad.append("the page was not uploaded")
        if upload(dav, 2) or upload(dav, 1): bad.append("an older page replaced a newer one")
        if not upload(dav, 3): bad.append("a newer page was not uploaded")
        for name, (found, args) in browsers.items():
            exe = next(filter(None, map(shutil.which, found)), None)
            if not exe: stop(f"{name} is not installed, so the page cannot be tried in it")
            seed(dav)
            bad += browse(name, [exe, *args], dav)
        kept = dav.call("GET", "xnotes/Maths/Behind.xnote")
        if kept != b"Maths/Behind.xnote": bad.append("a note was changed")
        dav.call("DELETE", f"{VIEW}/index.html"); dav.call("PUT", f"{VIEW}/index.html", b"mine")
        try: upload(dav, 9); bad.append("somebody else's page was replaced")
        except SystemExit: pass
        print("   upload: " + ("passed" if not [b for b in bad if "page was" in b or "replaced" in b] else "FAILED"))
        if bad: stop("the page did not pass: " + "; ".join(bad))
    finally:
        subprocess.run(["docker", "rm", "-f", box], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


# --- the real server ---

def signed_in():
    r = subprocess.run(["secret-tool", "lookup", *KEY], capture_output=True, text=True)
    if r.returncode or not r.stdout: stop("sign in first, in a terminal: python3 tools/page.py login")
    s = json.loads(r.stdout)
    return Dav(s["url"], s["user"], s["password"])


def login():
    if not shutil.which("secret-tool"): stop("secret-tool (libsecret) is needed to keep the login")
    url = input("WebDAV address, as in the app: ").strip().rstrip("/")
    if "://" not in url: url = "https://" + url
    if not url.startswith("https://"): stop("the address must be https")
    url = url.removesuffix("/xnotes-view").removesuffix("/xnotes-pdf").removesuffix("/xnotes")
    user, password = input("User name: ").strip(), getpass.getpass("Password (not shown): ")
    if Dav(url, user, password).call("PROPFIND", "xnotes/", Depth="0") is None: stop("there is no xnotes folder at that address")
    subprocess.run(["secret-tool", "store", "--label=xnotes notes page", *KEY], input=json.dumps({"url": url, "user": user, "password": password}), text=True, check=True)
    print("Signed in. The login is in this computer's keyring.")


def git(*a):
    return subprocess.run(["git", "-C", REPO, *a], check=True, capture_output=True, text=True).stdout.strip()


def numbered():
    """Whether the page is as it was when VERSION was last raised."""
    return git("log", "-1", "--format=%H", "--", str(VIEWER)) == git("log", "-1", "--format=%H", "--", str(VERSION))


def publish():
    if git("branch", "--show-current") != "webdav": stop("switch to the webdav branch first")
    if git("status", "--porcelain"): stop("there are uncommitted changes")
    dav = signed_in()
    test()
    version = int(VERSION.read_text())
    if not numbered():
        version = max(version + 1, int(datetime.date.today().strftime("%Y%m%d")) * 100 + 1)
        VERSION.write_text(f"{version}\n")
        git("commit", "-qm", f"Release notes page {version}", "--", str(VERSION))
    print(f"== uploading page {version}")
    sent = upload(dav, version)
    git("push", "-q", "fork", "webdav")
    print(f"Published page {version}. Refresh the browser to see it." if sent else "The server already has this page or a newer one. Nothing was uploaded.")


if __name__ == "__main__":
    todo = {"login": login, "test": test, "publish": publish}.get(sys.argv[1] if len(sys.argv) == 2 else "")
    todo() if todo else print(__doc__)
