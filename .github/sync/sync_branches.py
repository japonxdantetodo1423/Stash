#!/usr/bin/env python3
"""Sincronizacion de ramas de japonxdantetodo1423/Stash con la base (master) y upstream.

Regla estricta pre-ejecucion: revisar/sincronizar/actualizar ramas antes de cualquier trabajo.

Estrategia (validada localmente contra el arbol real del repo):
  0. master <- upstream/master (merge limpio; push).
  1. Ramas del motor de transiciones (NowPlayingScreen.kt, 1 archivo en conflicto):
     resolucion embebida (imports ambos lados; CaratulasTransitionBox + shownArt plegado).
  2. Ramas del linaje offline-covers/CI sin schema Room: lado master en TrackDao.kt
     re-anadiendo los metodos fork ausentes; AlbumArtCache.kt lado rama + cachedArt;
     docs/** conserva lado rama; resto toma version de master (upstream supersedeo
     la implementacion #928 del fork con una mas completa).
  3. Ramas con add/add del schema Room v82 (82.json + StashDatabase.kt + migraciones):
     PENDIENTE MANUAL - no se tocan (requiere cirugia de schema; se reportan).

Cada rama solo se empuja si pasa la validacion: sin marcadores de conflicto,
sin declaraciones duplicadas en los archivos de union, sin simbolos referenciados
sin definicion (lista #928) y balance de llaves correcto en los archivos resueltos.

Uso:  python3 sync_branches.py [--dry-run]
"""
import re
import subprocess
import sys

REPO = "."
DRY = "--dry-run" in sys.argv
REPORT = []

P1_BRANCHES = ["transiciones", "configuracion-mas-transiciones", "ci/build-logs"]
AB_BRANCHES = [
    "feat/cover-storage-default-read-from-audio",
    "feat/offline-album-art-backfill",
    "feat/offline-art-system-provider",
    "fix/offline-album-art-blank",
    "chore/carriage-test",
    "ci/apk-v4",
    "verify/stash-caratulas",
    "verify/stash-caratulas-v4",
    "consolidation/v10",
]
SKIP_BRANCHES = [  # add/add del schema Room v82 - cirugia manual, no forzar
    "feat/offline-artist-photos",
    "feat/offline-covers-complete",
    "feat/offline-covers-v9",
    "feat/offline-covers-v10",
    "verify/stash-caratulas-v5",
    "verify/stash-caratulas-v6",
    "verify/stash-caratulas-v8",
]
NOWPLAYING = "feature/nowplaying/src/main/kotlin/com/stash/feature/nowplaying/NowPlayingScreen.kt"
TRACKDAO = "core/data/src/main/kotlin/com/stash/core/data/db/dao/TrackDao.kt"
ALBUMARTCACHE = "data/download/src/main/kotlin/com/stash/data/download/files/AlbumArtCache.kt"
SYMBOLS = [
    "DownloadedCoverStore", "DownloadedArtBackfillScheduler",
    "countOtherTracksWithAlbumArtPath", "distinctAlbumArtPaths", "clearAlbumArtPath",
    "addressForNewCover", "persistArtFile", "persistCoverArtPath",
    "EmbeddedArtSource", "AlbumCoverStorageMode", "wantsDurableCopy",
]


def run(*args, allow_fail=False):
    r = subprocess.run(args, capture_output=True, text=True)
    if r.returncode != 0 and not allow_fail:
        raise RuntimeError(f"{args}: {r.stderr.strip()[:500]}")
    return r


def git(*args, allow_fail=False):
    return run("git", *args, allow_fail=allow_fail)


def log(msg):
    print(msg, flush=True)
    REPORT.append(msg)


# ---------------------------------------------------------------- resolutores

HUNK = re.compile(r"<<<<<<< HEAD\n(.*?)=======\n(.*?)>>>>>>> [^\n]*\n", re.S)


def resolve_nowplaying(path):
    """Hunk 1 (imports): ambos lados. Hunk 2: lado rama + shownArt plegado."""
    src = open(path, encoding="utf-8").read()
    hunks = HUNK.findall(src)
    if len(hunks) != 2:
        return f"ERROR: {len(hunks)} hunks (esperados 2)"
    imp_ours, imp_theirs = hunks[0]
    face_ours, face_theirs = hunks[1]
    if "CaratulasTransitionBox" not in imp_ours or "import com.stash.core.model.shownArt" not in imp_theirs:
        return "ERROR: hunk de imports inesperado"
    if "CaratulasTransitionBox" not in face_ours or "shownArt" not in face_theirs:
        return "ERROR: hunk de front-face inesperado"
    merged_imports = imp_theirs + imp_ours
    face = face_ours.replace(
        "target = CoverKey(track?.albumArtPath, track?.albumArtUrl),",
        "target = CoverKey(null, track?.shownArt),\n"
        "                                                    // shownArt (upstream): la unica direccion que\n"
        "                                                    // muestra el audio en reproduccion - portada\n"
        "                                                    // playing-as, archivo local o URL remota.",
    )
    if "CoverKey(null, track?.shownArt)" not in face:
        return "ERROR: no se pudo plegar shownArt"
    idx = [0]

    def repl(_m):
        out = merged_imports if idx[0] == 0 else face
        idx[0] += 1
        return out

    open(path, "w", encoding="utf-8").write(HUNK.sub(repl, src))
    return "OK"


def resolve_trackdao(path):
    """Hunk -> lado master (su bloque #928 evolucionado); se vuelven a anadir los
    metodos fork del lado rama que master no define (puros @Query, aditivos).
    Luego se deduplican firmas identicas (ambos lados pueden definir el mismo
    metodo en zonas distintas del archivo)."""
    src = open(path, encoding="utf-8").read()
    added = []
    hunks = HUNK.findall(src)
    if hunks:
        ours, _theirs = hunks[0]
        src = HUNK.sub(lambda m: m.group(2), src)
        for chunk in re.split(r"\n\s*\n", ours):
            if "fun " not in chunk:
                continue
            m = re.search(r"(?:suspend )?fun\s+([A-Za-z_][A-Za-z0-9_]*)", chunk)
            if m and not re.search(rf"\bfun\s+{m.group(1)}\b", src):
                added.append(m.group(1))
                i = src.index("interface TrackDao")
                ob = src.index("{", i)
                end = find_block_end(src, ob)
                if end < 0:
                    return "ERROR: cierre de interface TrackDao no encontrado"
                block = chunk.rstrip()
                src = src[:end - 1] + "\n\n" + block + "\n" + src[end - 1:]
    src, dropped = dedup_identical(src)
    open(path, "w", encoding="utf-8").write(src)
    return f"OK (lado master; metodos fork re-anadidos: {added or 'ninguno'}; duplicados eliminados: {dropped or 'ninguno'})"


def dedup_identical(src):
    """Elimina bloques de metodo con firma repetida (mismo nombre y parametros).
    Prefiere conservar la variante que declara tipo de retorno (la de master,
    que es la que usa el codigo vivo). Devuelve (texto_limpio, nombres_eliminados)."""
    sig_re = re.compile(r"(?:suspend )?fun\s+([A-Za-z_][A-Za-z0-9_]*)\(([^)]*)\)")
    parts = re.split(r"(\n\s*\n)", src)
    entries = []
    for idx, chunk in enumerate(parts):
        if not (chunk and re.match(r"\s*(/\*\*|@|\s*(?:suspend )?fun\s)", chunk) and "fun " in chunk):
            continue
        m = sig_re.search(chunk)
        if not m:
            continue
        lines = chunk.split("\n")
        start = next(i for i, ln in enumerate(lines) if re.search(r"(?:suspend )?fun\s+" + re.escape(m.group(1)) + r"\b", ln))
        sigtxt = "\n".join(lines[start:start + 8])
        has_return = re.search(r"\)\s*:\s*[A-Za-z_<>\?\[\]\.]+", sigtxt) is not None
        entries.append((idx, (m.group(1), re.sub(r"\s+", "", m.group(2))), has_return, m.group(1)))
    drop = set()
    winners = {}
    for idx, key, has_return, name in entries:
        if key not in winners:
            winners[key] = (idx, has_return)
        elif has_return and not winners[key][1]:
            drop.add(winners[key][0])
            winners[key] = (idx, True)
        else:
            drop.add(idx)
    dropped_names = [e[3] for e in entries if e[0] in drop]
    out = [c for i, c in enumerate(parts) if i not in drop]
    return "".join(out), dropped_names


def brace_balance(text):
    """Balance de llaves fuera de literales/comentarios (aproximacion suficiente)."""
    text = re.sub(r'"""[\s\S]*?"""', "", text)
    text = re.sub(r'"(?:\\.|[^"\\])*"', "", text)
    text = re.sub(r"//[^\n]*", "", text)
    text = re.sub(r"/\*[\s\S]*?\*/", "", text)
    return text.count("{") - text.count("}")


def fun_names(text):
    return re.findall(r"\b(?:suspend )?fun\s+(?:`([^`]+)`|([A-Za-z_][A-Za-z0-9_]*))", text)


def dup_funs(text):
    names = []
    for a, b in fun_names(text):
        names.append(a or b)
    seen, dups = set(), set()
    for n in names:
        if n in seen:
            dups.add(n)
        seen.add(n)
    return sorted(dups)


MASK_RE = re.compile(
    r'"""[\s\S]*?"""'          # string triple (SQL de @Query)
    r'|"(?:\\.|[^"\\\n])*"'    # string de linea
    r"|'[^\n']*'"              # char/string simple (evita comillas sueltas en SQL)
    r"|//[^\n]*"               # comentario de linea
    r"|/\*[\s\S]*?\*/",        # comentario de bloque
)


def find_block_end(text, start_idx):
    """Indice justo tras la llave que cierra el bloque abierto en start_idx (que debe apuntar a '{').
    Ignora el contenido de literales y comentarios mediante un tokenizador de rangos."""
    masked = bytearray(len(text))
    for m in MASK_RE.finditer(text):
        for i in range(m.start(), m.end()):
            masked[i] = 1
    depth = 0
    for i in range(start_idx, len(text)):
        if masked[i]:
            continue
        c = text[i]
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return i + 1
    return -1


def resolve_albumartcache(path, master_ref):
    """Lado rama en el hunk (conserva constructor y metodos #928 del fork) y,
    si master anadio metodos nuevos (cachedArt, usado por DownloadedArtKeeper),
    se insertan tras resolveArt. Todo el contenido auto-fusionado se conserva."""
    src = open(path, encoding="utf-8").read()
    notes = []
    if "<<<<<<< HEAD" in src:
        n = [0]

        def repl(m):
            n[0] += 1
            return m.group(1)

        src = HUNK.sub(repl, src)
        notes.append(f"lado rama en {n[0]} hunk(s)")
    if "fun cachedArt" not in src:
        master_src = git("show", f"{master_ref}:{path}").stdout
        m = re.search(r"    /\*\*\n     \* The cover for \[url\] when the cache still has it.*?\n    \}\n", master_src, re.S)
        if not m:
            return "ERROR: bloque cachedArt no encontrado en master"
        block = m.group(0)
        anchor = re.search(r"suspend fun resolveArt\(", src)
        if anchor:
            end = find_block_end(src, src.index("{", anchor.start()))
            if end < 0:
                return "ERROR: fin de resolveArt no encontrado"
            src = src[:end] + "\n" + block + src[end:]
        else:
            src = src.replace("    companion object {", block + "\n    companion object {", 1)
        notes.append("+cachedArt (master)")
    open(path, "w", encoding="utf-8").write(src)
    return ", ".join(notes) if notes else "sin cambios"


# ---------------------------------------------------------------- validacion

def validate_branch(branch):
    ok = True
    marks = git("grep", "-l", "-E", r"^(<{7} |={7}$|>{7} )", "HEAD", "--", "*.kt", "*.kts", "*.json", "*.yml", "*.xml", allow_fail=True)
    if marks.returncode == 0 and marks.stdout.strip():
        ok = False
        log(f"    FALLO validacion: marcadores de conflicto en: {marks.stdout.strip()[:300]}")
    for path in (NOWPLAYING, TRACKDAO, ALBUMARTCACHE):
        r = git("cat-file", "-e", f"HEAD:{path}", allow_fail=True)
        if r.returncode == 0:
            text = git("show", f"HEAD:{path}").stdout
            bal = brace_balance(text)
            if bal != 0:
                ok = False
                log(f"    FALLO validacion: {path} balance de llaves = {bal}")
            dups = dup_funs(text)
            if dups:
                ok = False
                log(f"    FALLO validacion: {path} funciones duplicadas: {dups}")
    dangling = []
    for s in SYMBOLS:
        refs = git("grep", "-l", rf"\b{s}\b", "HEAD", "--", "*.kt", allow_fail=True)
        if refs.returncode == 0 and refs.stdout.strip():
            defs = git("grep", "-l", "-E", rf"(class|object|interface|enum class|suspend fun|fun|val)\s+{s}\b", "HEAD", "--", "*.kt", allow_fail=True)
            if not (defs.returncode == 0 and defs.stdout.strip()):
                dangling.append(s)
    if dangling:
        ok = False
        log(f"    FALLO validacion: simbolos sin definicion: {dangling}")
    return ok


# ---------------------------------------------------------------- operaciones

def merge_base_synced():
    git("fetch", "origin", "--prune")
    git("fetch", "upstream", "master")
    git("checkout", "master")
    git("reset", "--hard", "origin/master")
    r = git("merge", "upstream/master", "--no-edit", allow_fail=True)
    if r.returncode == 0:
        return "merge limpio"
    log(f"    master: MERGE CON CONFLICTOS - abortando (no forzar)")
    git("merge", "--abort", allow_fail=True)
    return "CONFLICTO (pendiente manual)"


def sync_branch(branch, mode):
    log(f"[{branch}]")
    anc = git("merge-base", "--is-ancestor", "master", f"origin/{branch}", allow_fail=True)
    if anc.returncode == 0:
        log("    ya contiene la base sincronizada - nada que hacer")
        return
    git("checkout", "-B", "syncwork", f"origin/{branch}")
    r = git("merge", "master", "--no-edit", allow_fail=True)
    if r.returncode == 0:
        log("    merge limpio, sin conflictos")
    conflicts = git("diff", "--name-only", "--diff-filter=U").stdout.split()
    if r.returncode != 0:
        if not conflicts:
            log(f"    ERROR: merge fallo sin conflictos: {r.stderr.strip()[:300]}")
            git("merge", "--abort", allow_fail=True)
            return
        log(f"    conflictos: {conflicts}")
        notes = []
        for f in conflicts:
            if f == NOWPLAYING and mode == "p1":
                notes.append(f"{f}: {resolve_nowplaying(f)}")
            elif f == TRACKDAO and mode == "ab":
                notes.append(f"{f}: {resolve_trackdao(f)}")
            elif f == ALBUMARTCACHE and mode == "ab":
                notes.append(f"{f}: {resolve_albumartcache(f, 'master')}")
            elif f.startswith("docs/"):
                git("checkout", "--ours", "--", f)
                notes.append(f"{f}: version de la rama")
            else:
                git("checkout", "master", "--", f)
                notes.append(f"{f}: version de master")
        for n in notes:
            log(f"    {n}")
    # Normalizacion en ambos caminos (merge limpio o resuelto): dedup de firmas
    # identicas que ambos lados pudieron anadir en zonas distintas del archivo.
    dedup_notes = []
    for path in (TRACKDAO, ALBUMARTCACHE):
        try:
            src = open(path, encoding="utf-8").read()
        except FileNotFoundError:
            continue
        new, dropped = dedup_identical(src)
        if dropped:
            open(path, "w", encoding="utf-8").write(new)
            dedup_notes.append(f"{path}: dedup {dropped}")
    for n in dedup_notes:
        log(f"    {n}")
    if r.returncode != 0:
        git("add", "-A")
        git("commit", "-m",
            f"Merge base master into {branch} (sync): conflictos resueltos\n\n"
            f"Motor de transiciones/caratulas conservado; implementacion #928 de\n"
            f"upstream conservada; cambios intencionales de la rama preservados.\n\n"
            + "\n".join(f"- {n}" for n in notes + dedup_notes))
    elif dedup_notes:
        git("add", "-A")
        git("commit", "-m",
            f"Merge base master into {branch} (sync): dedup de firmas duplicadas\n\n"
            + "\n".join(f"- {n}" for n in dedup_notes))
    if not validate_branch(branch):
        log("    NO SE EMPUJA: validacion fallo (queda pendiente, sin perder nada)")
        git("checkout", "master")
        return
    if DRY:
        log("    validacion OK (dry-run: sin push)")
    else:
        git("push", "origin", f"HEAD:refs/heads/{branch}")
        log("    validacion OK - empujada")
    git("checkout", "master")


def main():
    log("== 0) Sincronizacion de la base: master <- upstream/master ==")
    state = merge_base_synced()
    log(f"    master: {state}")
    if "CONFLICTO" in state:
        log("    ABORTANDO todo: la base debe quedar sincronizada antes de tocar ramas")
        return
    if not DRY:
        git("push", "origin", "master")
        log("    master empujada")
    for b in P1_BRANCHES:
        try:
            sync_branch(b, "p1")
        except Exception as e:
            log(f"    ERROR en {b}: {e}")
            git("merge", "--abort", allow_fail=True)
            git("checkout", "master", allow_fail=True)
    for b in AB_BRANCHES:
        try:
            sync_branch(b, "ab")
        except Exception as e:
            log(f"    ERROR en {b}: {e}")
            git("merge", "--abort", allow_fail=True)
            git("checkout", "master", allow_fail=True)
    log("== Ramas PENDIENTES MANUAL (schema Room v82 add/add; sin tocar, sin perder commits) ==")
    for b in SKIP_BRANCHES:
        log(f"    [{b}] requiere fusion manual del schema (82.json/StashDatabase/Migracion v82)")
    write_report()


def write_report():
    try:
        import os
        os.makedirs(".github/sync", exist_ok=True)
        with open(".github/sync/sync-report.md", "w", encoding="utf-8") as fh:
            fh.write("# Reporte de sincronizacion de ramas\n\n```\n" + "\n".join(REPORT) + "\n```\n")
        if not DRY:
            git("checkout", "-B", "ci/branch-sync", "origin/ci/branch-sync")
            git("add", ".github/sync/sync-report.md")
            git("commit", "-m", "chore(sync): reporte de sincronizacion de ramas", allow_fail=True)
            git("push", "origin", "HEAD:refs/heads/ci/branch-sync", allow_fail=True)
            git("checkout", "master")
    except Exception as e:
        log(f"    (aviso) reporte no escrito: {e}")


if __name__ == "__main__":
    main()
