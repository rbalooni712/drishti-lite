#!/usr/bin/env python3
"""
Catches the Compose mistakes a non-Android compiler cannot: a symbol used
without its import, and a reference to a theme colour that no longer exists.

Both have broken a CI build. Run before pushing:
    python3 tools/host-tests/check_imports.py
"""
import re, sys, glob, os

ROOT = os.path.join(os.path.dirname(__file__), "..", "..", "app", "src", "main", "java", "com", "drishti", "lite")

# Extension functions: an import is needed whether they are written as
# `name(...)` or `thing.name(...)`.
EXTENSIONS = """
fillMaxSize fillMaxWidth fillMaxHeight padding height width size background border clickable
verticalScroll horizontalScroll safeDrawingPadding offset clip
drawIntoCanvas asImageBitmap
""".split()

# Top-level functions and types: only a bare call counts. A method call such as
# `launcher.launch(...)` is a member of some object and needs no import, so
# these are never matched against `.name(`.
TOPLEVEL = """
Row Column Box Spacer Arrangement Alignment Canvas LazyColumn rememberScrollState
Text Button OutlinedButton TextButton Card CardDefaults ButtonDefaults Switch Slider
AlertDialog MaterialTheme Surface Tab TabRow HorizontalDivider FilterChip Typography
darkColorScheme remember rememberSaveable mutableStateOf mutableIntStateOf mutableStateMapOf
rememberCoroutineScope LaunchedEffect
Modifier Color Offset IntOffset IntSize Stroke Path PathEffect
FontWeight FontFamily TextStyle Dispatchers FileProvider
""".split()

def strip(src):
    src = re.sub(r'"""(?:.|\n)*?"""', '""', src)
    src = re.sub(r'"(?:\\.|[^"\\\n])*"', '""', src)
    src = re.sub(r'//.*$', '', src, flags=re.M)
    src = re.sub(r'/\*(?:.|\n)*?\*/', '', src)
    return src

def main():
    files = sorted(glob.glob(os.path.join(ROOT, "**", "*.kt"), recursive=True))
    # every DColors member that exists
    theme = open(os.path.join(ROOT, "ui", "Theme.kt")).read()
    have = set(re.findall(r'^\s+(?:val|fun)\s+([A-Za-z0-9_]+)', theme, re.M))

    problems = []
    for f in files:
        src = open(f).read()
        imports = set(m.split('.')[-1] for m in re.findall(r'^import\s+([\w.]+)', src, re.M))
        body = strip(re.sub(r'^import.*$', '', src, flags=re.M))
        local = set(re.findall(r'(?:fun|class|object|val|var)\s+([A-Za-z_][A-Za-z0-9_]*)', body))
        rel = os.path.relpath(f, ROOT)

        # Compose modifier extensions exist only in UI files. Checking them
        # elsewhere produced a false positive on SparseArray.size(), which is a
        # plain method call that happens to share a name with one of them.
        ext = EXTENSIONS if ("/ui/" in rel or rel.startswith("ui/")) else []
        for sym in ext:
            used = re.search(r'(?<![\w.])%s\s*\(' % sym, body) or re.search(r'\.%s\s*\(' % sym, body)
            if used and sym not in imports and sym not in local:
                problems.append(f"{rel}: uses extension '{sym}' but does not import it")

        for sym in TOPLEVEL:
            # bare use only - never `something.name(`
            if re.search(r'(?<![\w.])%s\s*[({]' % sym, body) and sym not in imports and sym not in local:
                problems.append(f"{rel}: uses '{sym}' but does not import it")

        for member in set(re.findall(r'DColors\.([A-Za-z0-9_]+)', body)):
            if member not in have:
                problems.append(f"{rel}: DColors.{member} does not exist in Theme.kt")

    if problems:
        print("PROBLEMS FOUND:")
        for p in sorted(set(problems)):
            print("  " + p)
        return 1
    print("check_imports: all %d files clean" % len(files))
    return 0

sys.exit(main())
