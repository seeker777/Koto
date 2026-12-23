# Koto

Private manga/manhwa reader for Android, based on the original
[Kototoro](https://github.com/Kototoro-app/Kototoro) (v2.7.4).

Koto is manga-only: video, novels, and the upstream translation/OCR/
super-resolution stack (with their heavy libraries) are removed. In their
place it carries its own Arabic translation system:

- Whole-chapter translation (Google) stored as one CBZ per chapter,
  readable offline; Gemini is available for reader-opened pages only.
- English and Korean sources into Modern Standard Arabic (فصحى).
- Bubble-colour-matched patches, font size 1–100 (50 is the original
  size), optional Bold, Arabic font choices.
- Instant deletion of downloaded chapters, blue chapter-selection frame,
  and a trimmed settings root.

Extension management and all source types from upstream remain available;
the app itself only presents manga/manhwa content.

Private project — not published. Builds are produced manually as GitHub
Actions artifacts.

## License

Apache License 2.0, as upstream. See [LICENSE](LICENSE).
