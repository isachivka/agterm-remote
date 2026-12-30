# Code taken from other projects

Each entry says where a file came from, at which commit, and what was changed, so that the next update
can start from the difference and not from a guess. Library dependencies are not listed here: Gradle
names those.

To see what changed upstream since a file was taken, in a clone of that project:

```bash
git diff <commit>..origin/HEAD -- <path>
```

When you update a file here, update its commit in the same change.

## agdroid

<https://github.com/airobot/agdroid>, MIT, Copyright (c) 2026 Viktor Usachev. The licence text is in
[`app/src/main/assets/licenses/agdroid.txt`](app/src/main/assets/licenses/agdroid.txt) and ships inside
the app.

Taken at commit `9ed4d9717b5e2fd77eff0958c61adece5429d2eb`.

### agdroid: Answer.kt

- Here: `app/src/main/java/dev/isachivka/agtermremote/pages/Answer.kt`
- There: `app/src/main/java/dev/agdroid/core/FormDraft.kt`, and the question's fields from
  `app/src/main/java/dev/agdroid/core/Presentation.kt`
- Changed: comments rewritten in English; the validation is a method of the question; choices are toggled
  by id and not by position; the free row has an action of its own.

### agdroid: QuestionDialog.kt

- Here: `app/src/main/java/dev/isachivka/agtermremote/pages/QuestionDialog.kt`
- There: `AskDialog` in `app/src/main/java/dev/agdroid/ui/PaneOverlay.kt`, and
  `app/src/main/java/dev/agdroid/ui/AskForm.kt`
- Changed: comments rewritten in English; the dialog takes a question and a callback in place of the
  stream; a whole row is one control for a screen reader; the clock only shows the time, and agterm ends
  the question.

## agterm

<https://github.com/umputun/agterm>, MIT. No file is copied yet. The bridge speaks the protocol of its
viewers, which is internal to agterm and carries no promise of staying the same. It was written and
tested against agterm 0.50.0, commit `42767018`; after an agterm update these are the files to compare:

- `agtermCore/Sources/agtermCore/PresentationFrames.swift`, `PresentationFrame+Codable.swift` and
  `PresentationHub.swift`: the presentation stream (`bridge/internal/pages`)
- `agtermCore/Sources/agtermCore/PageServeStream.swift` and `PageServeStream+Review.swift`: a page's own
  channel
- `scripts/zmx-patches`: leading a pane (`bridge/internal/zmxhold`)

`BOS_REAL_AGTERM=1 go test ./internal/api -run TestRealAgtermPages -count=1 -v` in `bridge/` checks the
whole exchange against the agterm on this Mac, in a session of its own.
