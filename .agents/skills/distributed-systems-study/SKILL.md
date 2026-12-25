---
name: distributed-systems-study
description: >-
  Guides the distributed systems study workflow in this workspace: reading
  chronologically saved lecture screenshots, organizing them into topic
  subfolders to avoid re-scanning, writing clear from-scratch Markdown notes
  with Mermaid replications of slide diagrams and extra real-world context,
  and walking through code step-by-step side-by-side. Use whenever the user
  shares new lecture transcripts, screenshots, resources, or code in this
  repository.
---

# Distributed Systems Study Workflow

Follow this end-to-end procedure whenever the user adds new lecture notes, transcripts, code, or screenshots while studying distributed systems in this workspace.

## 0. Parallel Background Note-Making During Interactive Sessions

- When the user is actively setting up tools, debugging, or coding interactively with you in the foreground, **do not block the conversation** on long note-writing or screenshot-filing passes.
- Spawn a background subagent (using `invoke_subagent` with `TypeName: "self"`, `Model: "inherit"` or `"flash"`, e.g., Role `"Background Note Scribe"`) to read new screenshots, organize them into topic subfolders, and update `notes.md` in parallel while you immediately guide the user in the foreground.
- Whenever you explain a tricky concept or answer a conceptual question during an interactive session (e.g., threads, `Watcher`, edge cases), also have the background subagent integrate that clearer from-scratch explanation and any supporting Mermaid diagrams cleanly into the current topic's `notes.md`.
- Avoid launching multiple background writers on the *same* `notes.md` simultaneously—keep one note-taking subagent per topic update at a time.

## 1. Check & Read New Screenshots Chronologically

1. Check the workspace root for any auto-saved screenshot folders (such as `2026-12/` or other `YYYY-MM/` directories) or user-provided image paths.
2. Sort new images chronologically by `LastWriteTime` before reading so slides stay in lecture order:
   ```powershell
   Get-ChildItem "<drop-folder>" | Sort-Object LastWriteTime | Select-Object Name, LastWriteTime, Length
   ```
3. Read every new screenshot with `read_file` (batching parallel reads) and extract all text, slide titles, concrete examples (e.g., filenames, PIDs, paths, error cases), and visual diagrams.

## 2. Group Processed Screenshots Into Topic Subfolders

1. Create a topic folder under `topics/<NN-topic-slug>/screenshots/<lecture-or-subtopic>/` (for example, `topics/01-intro-and-zookeeper-leader-election/screenshots/lecture-01-motivation-and-definition/`).
2. Move all analyzed screenshots from the drop folder into the appropriate topic/lecture subfolder.
3. Verify the drop folder is empty (`0` remaining processed files) so previously analyzed images are never re-scanned in future sessions.

## 3. Write Detailed Notes (`topics/<NN-topic-slug>/notes.md`)

1. **Incorporate Screenshot Content Directly:** Use exact terms, paths, examples, and concepts observed in the screenshots and transcripts—do not ignore slide details.
2. **Replicate Diagrams in Mermaid:** Recreate every meaningful diagram from the screenshots directly inside the relevant section using valid Mermaid (`flowchart TD/LR`, `sequenceDiagram`, `stateDiagram-v2`, etc.), and add Mermaid diagrams wherever visual intuition helps.
   - Quote node labels containing parentheses, slashes, or brackets (e.g., `NodeA["Label (Detail)"]`).
   - Avoid HTML tags inside Mermaid labels.
3. **Explain From Scratch + Extra Context:**
   - Start from fundamentals in a clear, simple, doable way.
   - Add deeper distributed systems context from industry and literature (trade-offs, failure modes, real-world systems, edge cases).
   - Explain thoroughly and properly—**never** pad or bloat with unnecessary filler just to inflate length.
4. **Link Grouped Slides:** Include a reference section at the bottom of `notes.md` with relative markdown links to every categorized screenshot in order.

## 4. Teach Code Side-by-Side (Separate From `topics/`, Built From Scratch)

- **`topics/<NN-topic-slug>/` is strictly for `notes.md` and `screenshots/` ONLY.** Never place `code/` inside `topics/`. Keep all coding projects in a **separate** root-level folder (e.g., `code/` or a folder chosen by the user).
- **Never pre-dump solution code or extract full zip projects** into the user's coding directory unless explicitly requested. If the user provides a reference zip/code, only read/inspect it as reference if asked—let the user **build their own code from scratch**, one small piece at a time.
- Break the implementation into small, logical increments (one file/method/block at a time).
- Explain **what** the current bit of code does, **how** it works under the hood, and **why** it is needed.
- Pause so the user can type or apply the change themselves side-by-side, verify it together, and then proceed to the next piece.

## 5. Verification Checklist

Before finishing a study update:
- Confirm all new screenshots were read and moved out of the drop folder (`0` remaining).
- Confirm all slide diagrams are replicated in Mermaid inside `notes.md`.
- Confirm all file/screenshot links resolve accurately inside `topics/<NN-topic-slug>/`.
