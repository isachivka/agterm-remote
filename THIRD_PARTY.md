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
  the question; what was typed outlives the screen; a button leaves the question to the Mac.

### agdroid: the review core

Kept as close to the original as possible: names, order and structure are the same, so a new version can
be taken by applying the upstream difference.

- Here: `app/src/main/java/dev/isachivka/agtermremote/pages/review/`
- There, under `app/src/main/java/dev/agdroid/`:
  - whole files: `core/Review.kt`, `core/ReviewModel.kt`, `core/ReviewPage.kt`, `core/ReviewHtml.kt`,
    `core/ReviewContent.kt`, `core/ReviewDiff.kt`, `core/UiText.kt`, `ssh/ReviewReplica.kt`
  - parts: `core/DiffPage.kt` (without `blocks` and `JsonLines`), `core/TextPage.kt` (only `grammar`),
    `core/MarkdownPage.kt` (only `isMarkdown`), `core/OfflinePage.kt` (only `seal`), `core/Pages.kt` (only
    `PageServeFrame` without the log frames, and `PageOrigin`), `ssh/PageServe.kt` (only `PageServeClient`)
- Tests: `app/src/test/java/dev/isachivka/agtermremote/pages/review/`, from `ReviewTest`, `ReviewModelTest`,
  `ReviewDiffTest`, `ReviewHtmlTest` (`core/`) and `ReviewReplicaTest` (`ssh/`) under
  `app/src/test/java/dev/agdroid/`
- Strings: `review_*`, `net_*` and `page_*` in `app/src/main/res/values/strings.xml`, under the same names
- Changed: comments rewritten in English; one package in place of `core` and `ssh`. `PageServeClient` owns no
  stream and no thread: it is given a function that sends a frame, `receive` takes a frame, `lost` and `close`
  end it, and a request that races with the end fails at once. Reading a log is left out. In
  `ReviewReplicaTest` a small fake drives that client in place of an ssh server. A push this version does not
  know no longer ends the channel. An end of the review that was sent and not answered has a reason of its own
  (`UNCONFIRMED`), and `ReviewReplica` keeps for the caller how the review was ended from here, whether the last
  text may be missing, and a failed end for a screen made after it.

### agdroid: the review screen

- Here: `ReviewScreen.kt` and `PageTheme.kt` in
  `app/src/main/java/dev/isachivka/agtermremote/pages/review/`
- There, under `app/src/main/java/dev/agdroid/`: `ui/ReviewScreen.kt`; the web view's helpers from
  `ui/PageScreen.kt`; `PageTheme` from `core/MarkdownPage.kt`
- Changed: comments rewritten in English; the colours are this app's theme; the bar with the title and the
  buttons, the lost connection and the end of a review belong to `pages/PaneScreen.kt`, which is not borrowed;
  the page's canvas is painted in the page's own background.

### agdroid: HTML pages

- Here: `app/src/main/java/dev/isachivka/agtermremote/pages/web/`, without `LivePages.kt` and `LocalDoor.kt`, which are not
  borrowed
- There, under `app/src/main/java/dev/agdroid/`: `PageBridge.kt` from `core/PageBridge.kt`; `PageSpec.kt` from
  `core/Pages.kt` (`PageSource`, `PresentationPage`, `PageRules`); `MarkdownDocument.kt` from `core/MarkdownPage.kt`
  and, for `PlainPages`, `ui/PageScreen.kt`; `LivePage.kt` and `PageWeb.kt` from `ui/PageScreen.kt`;
  `PageProfiles.kt` from `ui/PageProfiles.kt`
- Changed: comments rewritten in English; the web view belongs to the visit and not to the screen, so it survives a
  rotation; PDF, a text's search and log and offline documents are left out; `localhost` pages go through
  `LocalDoor.kt`, which is not borrowed; the history buttons are
  a row under the page; the site in the bar is the one on the screen even after a refused navigation; without WebView
  profiles all cookies are erased with the page.

## agterm

<https://github.com/umputun/agterm>, MIT, Copyright (c) 2026 Umputun. The licence text is in
[`app/src/main/assets/licenses/agterm.txt`](app/src/main/assets/licenses/agterm.txt) and ships inside the app.

### agterm: the review page

Taken from agdroid at the commit above, which took them from agterm. Compared with agterm at commit
`42767018`.

- Here: `app/src/main/assets/review/`, `app/src/main/assets/markdown/page.css` and `markdown/render.js`
- There: `agterm/Resources/review/` and the same two files in `agterm/Resources/markdown/`; in agdroid,
  `app/src/main/assets/review/` and `app/src/main/assets/markdown/`
- Not changed by agdroid: `review/document.js`, `review/review.css`, `markdown/page.css`
- Changed by agdroid: `review/shared.js` sends messages to `agdroidReview`, passes its strings through `t()`,
  takes Ctrl for commands and adds `agdroidLoad`; `review/render.js` passes its strings through `t()` and opens
  a link with Ctrl too; `review/diff.js` passes its strings through `t()`
- Changed here: a header in each file, and agdroid's comments rewritten in English

### agterm: the protocol

No code is copied for this. The bridge speaks the protocol of agterm's
viewers, which is internal to agterm and carries no promise of staying the same. It was written and
tested against agterm 0.50.0, commit `42767018`; after an agterm update these are the files to compare:

- `agtermCore/Sources/agtermCore/PresentationFrames.swift`, `PresentationFrame+Codable.swift` and
  `PresentationHub.swift`: the presentation stream (`bridge/internal/pages`)
- `agtermCore/Sources/agtermCore/PageServeStream.swift` and `PageServeStream+Review.swift`: a page's own
  channel
- `scripts/zmx-patches`: leading a pane (`bridge/internal/zmxhold`)

`BOS_REAL_AGTERM=1 go test ./internal/api -run TestRealAgtermPages -count=1 -v` in `bridge/` checks the
whole exchange against the agterm on this Mac, in a session of its own.

## markdown-it

<https://github.com/markdown-it/markdown-it>, version 14.1.0, MIT, Copyright (c) 2014 Vitaly Puzrin, Alex
Kocharin. The licence text is in
[`app/src/main/assets/licenses/markdown-it-14.1.0.txt`](app/src/main/assets/licenses/markdown-it-14.1.0.txt).

- Here: `app/src/main/assets/markdown/markdown-it-14.1.0.min.js`
- There: the minified build, as agterm and agdroid ship it
- Changed: nothing

## highlight.js

<https://github.com/highlightjs/highlight.js>, version 11.11.1, BSD 3-Clause, Copyright (c) 2006, Ivan Sagalaev.
The licence text is in
[`app/src/main/assets/licenses/highlight-11.11.1.txt`](app/src/main/assets/licenses/highlight-11.11.1.txt).

- Here: `app/src/main/assets/markdown/highlight-11.11.1.min.js`
- There: the minified build, as agterm and agdroid ship it
- Changed: nothing
