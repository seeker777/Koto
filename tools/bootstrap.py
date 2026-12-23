#!/usr/bin/env python3
"""One-time materialization of the clean Koto tree.

Runs once in CI on the imported upstream copy: resets to Kototoro v2.7.4,
applies the prepared Koto source files (tools/payload), removes video /
novels / upstream translation-OCR-super-resolution and dead modules,
restores binary assets (icons embedded here, Arabic fonts fetched from
Ahmed's public KoTo-Lite repo at a pinned commit), commits the result as
organized commits on branch `koto`, and deletes itself. The final tree
contains no bootstrap or patch scripts.
"""
import ast
import base64
import json
import pathlib
import shutil
import subprocess
import urllib.request

ROOT = pathlib.Path.cwd()
META = json.loads((ROOT / "tools" / "payload.json").read_text())
FONTS_URL = (
    "https://raw.githubusercontent.com/seeker777/KoTo-Lite/"
    "a64b698791e760dc2e7f465755259ac23dbb6520/fonts_b64.py"
)


def run(*args):
    print("+", " ".join(args), flush=True)
    subprocess.run(args, check=True)


def main():
    # Preserve payload + workflow outside the tree, then reset to base.
    stash = pathlib.Path("/tmp/koto-stash")
    if stash.exists():
        shutil.rmtree(stash)
    shutil.copytree(ROOT / "tools", stash / "tools")
    workflow = ROOT / ".github" / "workflows" / "koto-build.yml"
    if workflow.exists():
        (stash / "koto-build.yml").write_bytes(workflow.read_bytes())

    run("git", "config", "user.name", "Koto")
    run("git", "config", "user.email", "koto@users.noreply.github.com")
    run("git", "fetch", "--tags", "--force", "origin")
    run("git", "reset", "--hard", META["base"])
    run("git", "clean", "-fdx", "-e", "dist")

    # 1) Strip: video, novels, upstream translation/OCR/SR, dead modules.
    for path in META["deleted"]:
        target = ROOT / path
        if target.is_file() or target.is_symlink():
            target.unlink()
    # Remove every upstream workflow; Koto keeps one manual build workflow.
    workflows = ROOT / ".github" / "workflows"
    if workflows.exists():
        shutil.rmtree(workflows)
    workflows.mkdir(parents=True)
    if (stash / "koto-build.yml").exists():
        shutil.copyfile(stash / "koto-build.yml", workflows / "koto-build.yml")
    run("git", "add", "-A")
    run("git", "commit", "-m",
        "strip: remove video, novels and upstream translation/OCR/super-resolution",
        "-m", "Manga/manhwa only. Heavy libraries (media3 player, ONNX, OpenCV, "
              "DJL, Anime4K/ncnn, epublib hosts) and dead desktop/iOS modules go with them. "
              "Extension management and source types stay; the app presents manga only.")

    # 2) Koto source: translation system, identity, icon, settings, selection.
    for path in META["text_files"]:
        src = stash / "tools" / "payload" / path
        dst = ROOT / path
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(src, dst)
    for path, encoded in META["binary_files"].items():
        dst = ROOT / path
        dst.parent.mkdir(parents=True, exist_ok=True)
        dst.write_bytes(base64.b64decode(encoded))
    # Arabic fonts (binary, cannot travel through the connector push).
    fonts_dir = ROOT / "app/src/main/assets/fonts"
    fonts_dir.mkdir(parents=True, exist_ok=True)
    source = urllib.request.urlopen(FONTS_URL, timeout=120).read().decode()
    tree = ast.parse(source)
    fonts = None
    for node in tree.body:
        if isinstance(node, ast.Assign) and getattr(node.targets[0], "id", "") == "FONTS":
            fonts = ast.literal_eval(node.value)
    assert fonts, "FONTS dict not found in fonts_b64.py"
    for name, encoded in fonts.items():
        (fonts_dir / name).write_bytes(base64.b64decode(encoded))
    # No bootstrap leftovers in the clean tree.
    shutil.rmtree(ROOT / "tools", ignore_errors=True)
    run("git", "add", "-A")
    run("git", "commit", "-m",
        "feat: Koto identity and Arabic translation system",
        "-m", "App name Koto, own package (installs beside KoTo Lite), blue-on-white "
              "icon everywhere including notifications. Whole-chapter Google translation "
              "stored as one CBZ per chapter (offline), Gemini for reader pages only, "
              "English/Korean into fusha Arabic, bubble-colour patches, font size "
              "1-100 (50 = original), Bold switch, instant chapter deletion, blue "
              "chapter-selection frame, trimmed settings root.")

    run("git", "push", "--force", "origin", "HEAD:koto")
    print("KOTO_TREE_MATERIALIZED", subprocess.check_output(
        ["git", "rev-parse", "HEAD"], text=True).strip())


if __name__ == "__main__":
    main()
