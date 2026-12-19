"""Fester lokaler Einstieg: eigener Prozessverbund für zuverlässigen Abbruch."""
import os
import runpy
import sys

os.setsid()
pid_file, mode, target = sys.argv[1:4]
with open(pid_file, "w", encoding="ascii") as handle:
    handle.write(str(os.getpid()))
sys.argv = [target] + sys.argv[4:]
if mode == "script":
    runpy.run_path(target, run_name="__main__")
elif mode == "resolver":
    # Ausschließlich bereits mit der APK gelieferter, in NativeTools hashgeprüfter
    # Python-Code. Dateibasierter Import ermöglicht wiederverwendbare .pyc-Dateien;
    # Zipimport kompiliert dieselben Module sonst bei jedem Start erneut.
    import hashlib
    import pathlib
    import shutil
    import zipfile
    archive = pathlib.Path(target)
    fingerprint = hashlib.sha256(archive.read_bytes()).hexdigest()
    root = archive.with_name("yt-dlp-import")
    marker = root / ".ready"
    if not marker.is_file() or marker.read_text(encoding="ascii") != fingerprint:
        staging = archive.with_name("yt-dlp-import.new")
        if staging.exists():
            shutil.rmtree(staging)
        staging.mkdir()
        with zipfile.ZipFile(archive) as bundle:
            entries = bundle.infolist()
            if len(entries) > 20000 or sum(entry.file_size for entry in entries) > 100 * 1024 * 1024:
                raise ValueError("Bundled runtime exceeds limit")
            for entry in entries:
                destination = (staging / entry.filename).resolve()
                if not destination.is_relative_to(staging.resolve()):
                    raise ValueError("Invalid bundled path")
            bundle.extractall(staging)
        (staging / ".ready").write_text(fingerprint, encoding="ascii")
        # Der App-eigene Executor startet nur einen Resolverprozess gleichzeitig.
        if root.exists():
            shutil.rmtree(root)
        staging.replace(root)
    sys.path.insert(0, str(root))
    runpy.run_path(str(root / "__main__.py"), run_name="__main__")
else:
    os.execv(target, sys.argv)
