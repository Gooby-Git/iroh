#!/usr/bin/env python3
"""Pre-push content checks shared by the pre-push hook, gh-backup.sh and gh-release.sh.

Blocks: vendor binaries (AMD FidelityFX / NVIDIA NGX / DLSS / Streamline / XeSS, any .dll),
third-party jars, world data, files over 50 MB, credential-like files and secret patterns.
Never prints a secret value: only "path:line: rule (pattern name)".

Usage:
  prepush-check.py --worktree            files git would track now (tracked + untracked, not ignored)
  prepush-check.py --history             every blob reachable from any ref
  prepush-check.py --range <rev-list args...>   blobs introduced by that range (e.g. HEAD --not --remotes=origin)
  prepush-check.py --hook                read pre-push stdin lines (local ref/sha, remote ref/sha)
Allowlist: a file ".prepush-allow" in the repo root, lines "<rule|*> <path-glob>" (rules: vendor size jar world cred secret).
Exit 0 clean, 1 findings.
"""
import fnmatch, os, re, subprocess, sys

MAX = 50 * 1024 * 1024
SCAN_MAX = 2 * 1024 * 1024
ZERO = "0" * 40

VENDOR = re.compile(r"(^|/)(amd_fidelityfx[^/]*|ffx_[^/]*\.(dll|so)|nvngx[^/]*|nvsdk_ngx[^/]*|libiroh_nrd[^/]*|iroh_nrd[^/]*\.dll|IROH-PRIVATE-NVIDIA|libnvidia[^/]*|"
                    r"sl\.(interposer|common|dlss[^/]*|reflex|pcl|nis|deepdvc|dlss_g|dlss_d)[^/]*|"
                    r"nvrtc[^/]*|cudart[^/]*|libxess[^/]*|dlss[^/]*\.(dll|so|bin)|[^/]*\.dll)$", re.I)
VENDOR_DIR = re.compile(r"(^|/)(signedbin|streamline|ngx|dlss|nvidia[-_ ]sdk|DLSS-SDK|NVIDIAImageScaling)(/|$)", re.I)
JAR = re.compile(r"\.jar$", re.I)
JAR_OK = re.compile(r"(^|/)gradle/wrapper/gradle-wrapper\.jar$")
WORLD = re.compile(r"(^|/)(level\.dat|[^/]*\.mca|r\.-?\d+\.-?\d+\.mca|region/[^/]*)$", re.I)
CRED_FILE = re.compile(r"(^|/)(\.env(\..*)?|service\.json|credentials\.json|client_secret[^/]*\.json|[^/]*\.pem|id_rsa[^/]*|"
                       r"id_ed25519[^/]*|[^/]*\.p12|[^/]*\.pfx|\.netrc|\.npmrc|\.pypirc|settings\.local\.json|"
                       r"[^/]*\.keystore|[^/]*token[^/]*\.(txt|json))$", re.I)
SECRETS = [
    ("aws-access-key", re.compile(r"\bAKIA[0-9A-Z]{16}\b")),
    ("github-token", re.compile(r"\b(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{30,}\b|\bgithub_pat_[A-Za-z0-9_]{40,}\b")),
    ("anthropic-key", re.compile(r"\bsk-ant-[A-Za-z0-9_\-]{20,}")),
    ("openai-style-key", re.compile(r"\bsk-[A-Za-z0-9]{32,}\b")),
    ("google-api-key", re.compile(r"\bAIza[0-9A-Za-z_\-]{35}\b")),
    ("slack-token", re.compile(r"\bxox[abprs]-[A-Za-z0-9\-]{10,}")),
    ("discord-webhook", re.compile(r"discord(app)?\.com/api/webhooks/\d+/[A-Za-z0-9_\-]+")),
    ("private-key-block", re.compile(r"-----BEGIN (RSA |EC |DSA |OPENSSH |PGP )?PRIVATE KEY-----")),
    ("bearer-token", re.compile(r"[Aa]uthorization['\"]?\s*[:=]\s*['\"]?Bearer\s+[A-Za-z0-9._\-]{20,}")),
    ("assigned-secret", re.compile(r"(?i)\b(password|passwd|secret|api[_-]?key|access[_-]?token|auth[_-]?token|client[_-]?secret)\b"
                                   r"['\"]?\s*[:=]\s*['\"][A-Za-z0-9_\-/+=.]{16,}['\"]")),
]

def git(*a, inp=None, text=True):
    return subprocess.run(["git", *a], input=inp, capture_output=True, text=text, check=False)

def load_allow(root):
    out = []
    try:
        for ln in open(os.path.join(root, ".prepush-allow")):
            ln = ln.split("#")[0].strip()
            if ln:
                r, _, g = ln.partition(" ")
                out.append((r, g.strip()))
    except OSError:
        pass
    return out

def allowed(allow, rule, path):
    return any(r in ("*", rule) and fnmatch.fnmatch(path, g) for r, g in allow)

PRIVATE = re.compile(r"(^|/)iroh-native/lod/src/seed/|\.ircap$|(^|/)iroh-captures/")

def path_rules(path, size):
    f = []
    if VENDOR.search(path) or VENDOR_DIR.search(path):
        f.append(("vendor", "vendor binary or SDK path"))
    if JAR.search(path) and not JAR_OK.search(path):
        f.append(("jar", "jar file (third-party or build output)"))
    if WORLD.search(path):
        f.append(("world", "world/region data"))
    if CRED_FILE.search(path):
        f.append(("cred", "credential-like file name"))
    if PRIVATE.search(path):
        f.append(("private", "private-only source (Minecraft-derived port pending clean-room rewrite, or capture data)"))
    if size > MAX:
        f.append(("size", "%d MB over the 50 MB limit" % (size // 1048576)))
    return f

def scan_text(data):
    hits = []
    if b"\0" in data[:8192]:
        return hits
    txt = data.decode("utf-8", "replace")
    for i, line in enumerate(txt.splitlines(), 1):
        if len(line) > 4000:
            line = line[:4000]
        for name, rx in SECRETS:
            if rx.search(line):
                hits.append((i, name))
    return hits

def blobs_from_revlist(args):
    p = git("rev-list", "--objects", *args)
    if p.returncode:
        sys.stderr.write(p.stderr)
        sys.exit(2)
    items = []
    for ln in p.stdout.splitlines():
        sha, _, path = ln.partition(" ")
        if path:
            items.append((sha, path))
    return items

def check_blobs(items, allow):
    shas = "".join(s + "\n" for s, _ in items)
    meta = git("cat-file", "--batch-check=%(objectname) %(objecttype) %(objectsize)", inp=shas).stdout.splitlines()
    info = {}
    for ln in meta:
        s, t, z = ln.split()
        info[s] = (t, int(z))
    findings, seen = [], set()
    bat = subprocess.Popen(["git", "cat-file", "--batch"], stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    for sha, path in items:
        t, size = info.get(sha, ("", 0))
        if t != "blob":
            continue
        key = (sha, path)
        if key in seen:
            continue
        seen.add(key)
        for rule, why in path_rules(path, size):
            if not allowed(allow, rule, path):
                findings.append((path, 0, rule, why))
        data = b""
        bat.stdin.write((sha + "\n").encode()); bat.stdin.flush()
        hdr = bat.stdout.readline().split()
        n = int(hdr[2])
        body = bat.stdout.read(n); bat.stdout.read(1)
        if n <= SCAN_MAX and not allowed(allow, "secret", path):
            for ln, name in scan_text(body):
                findings.append((path, ln, "secret", name))
    bat.stdin.close(); bat.wait()
    return findings

def check_worktree(root, allow):
    p = git("ls-files", "-co", "--exclude-standard", "-z")
    findings = []
    for rel in p.stdout.split("\0"):
        if not rel:
            continue
        fp = os.path.join(root, rel)
        if not os.path.isfile(fp) or os.path.islink(fp):
            continue
        size = os.path.getsize(fp)
        for rule, why in path_rules(rel, size):
            if not allowed(allow, rule, rel):
                findings.append((rel, 0, rule, why))
        if size <= SCAN_MAX and not allowed(allow, "secret", rel):
            with open(fp, "rb") as fh:
                for ln, name in scan_text(fh.read()):
                    findings.append((rel, ln, "secret", name))
    return findings

def main():
    a = sys.argv[1:]
    if not a:
        print(__doc__); return 2
    root = git("rev-parse", "--show-toplevel").stdout.strip()
    os.chdir(root)
    allow = load_allow(root)
    mode = a[0]
    if mode == "--worktree":
        f = check_worktree(root, allow)
    elif mode == "--history":
        f = check_blobs(blobs_from_revlist(["--all"]), allow)
    elif mode == "--range":
        f = check_blobs(blobs_from_revlist(a[1:]), allow)
    elif mode == "--hook":
        remote = None
        f = []
        for ln in sys.stdin:
            parts = ln.split()
            if len(parts) != 4:
                continue
            lref, lsha, rref, rsha = parts
            if lsha == ZERO:
                continue
            args = [lsha, "--not", "--remotes=" + (os.environ.get("PREPUSH_REMOTE") or "origin")]
            if rsha != ZERO:
                args = [lsha, "--not", rsha]
            f += check_blobs(blobs_from_revlist(args), allow)
    else:
        print(__doc__); return 2
    for path, ln, rule, why in sorted(set(f)):
        print("BLOCKED %s: %s%s: %s" % (rule, path, (":%d" % ln) if ln else "", why))
    if f:
        print("pre-push check FAILED: %d finding(s). Nothing was pushed." % len(set(f)))
        return 1
    print("pre-push check clean")
    return 0

if __name__ == "__main__":
    sys.exit(main())
