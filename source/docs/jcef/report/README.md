# Course Project Report

The report source is `report.tex`. It follows the agreed nine-section
Course Project Report structure and covers Sprint 01 and Sprint 02 only.

## Before submission

Replace the two cover-page placeholders in `report.tex`:

- `[Insert the full names of all group members]`
- `[Insert the official submission date]`

Do not change the stated course header or instructor information unless the
course administration provides a correction.

## Build locally

From this directory, with a LaTeX distribution that includes latexmk,
TikZ, listings and the standard extra packages:

```bash
latexmk -pdf -interaction=nonstopmode -halt-on-error report.tex
```

The Windows GitHub Actions workflow compiles the report after the project
verification jobs, checks that the main content is 12–15 pages (excluding the
cover, contents/lists and references), and uploads the PDF as the
`course-project-report-pdf` artifact.

Screenshots are referenced from `../ai/evidence/`; keep that evidence folder
when moving the report source to Overleaf or another LaTeX workspace.
