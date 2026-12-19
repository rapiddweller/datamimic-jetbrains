# DATAMIMIC for JetBrains IDEs

Work on DATAMIMIC Platform projects in your IDE: synced project folders, edit locks, the platform's language server,
generation runs, and MCP access for IDE agents.

> **Requires a DATAMIMIC Enterprise Platform** and an account on it; the plugin does not work without one. Standalone
> DATAMIMIC CE projects are not supported.
>
> Status: early development. Requires a JetBrains IDE 2024.2+; the optional language-server integration requires
> 2025.2.1+.

## Features

**Platform projects** (DATAMIMIC tool window, left side)

- Sign in with your platform account; the session lasts 30 days ([ADR 0001](docs/adr/0001-platform-session-auth.md)).
- *Open Project* downloads a project to `~/DATAMIMIC/<platform>/<name>-<id>` and opens it as a normal project in a new
  window: Project view, search and agents work on real files ([ADR 0003](docs/adr/0003-local-project-folder.md)).
- The folder stays in sync: saves and changes made by agents upload; changes on the platform download, never over
  unsaved edits. Create, rename, move and delete in the Project view reach the platform. The platform stays the
  source of truth; a file changed on both sides shows a conflict banner (*Keep mine* / *Use the platform version*).
- Files deleted outside the IDE are never deleted on the platform without asking: a notification offers *Restore*
  or *Delete on platform…*.
- Each window is one platform project, like in the platform UI; it scopes files, locks and IDE agents
  ([ADR 0002](docs/adr/0002-active-project-scope.md)).
- IDE agents are connected to the project's MCP server automatically: Claude Code (local scope) and Junie
  (`.junie/mcp/mcp.json` plus the platform's agent guidance, see [Agent guidance](#agent-guidance)). The plugin creates and renews a short-lived project access
  token from the existing platform session. AI Assistant is off by default; enable **Settings | Tools | DATAMIMIC** to
  publish its project-scoped `.ai/mcp/mcp.json` entry.
- *New > DATAMIMIC File…* in the Project view creates a file from one of the platform's templates (entity data,
  weighting, scripts, templates, and more) with example content. The platform lists the file types
  ([ADR 0006](docs/adr/0006-file-creation-wizard.md)).
- *New > DATAMIMIC Model from File…* makes a model from a `.json`, `.xml` or `.csv` file. The platform writes the model
  into the selected folder. The template flow also writes a template. The source file can be anywhere on the disk. For a
  CSV file the dialog detects the delimiter, and you can change it. The dialog asks before it replaces existing files.
- *New > DATAMIMIC Migration…* migrates a GWA workbook (`.xlsm`) to an `.opctl.csv` file, or an AMA archive (`.ama`) with
  its `.ini` file to a model and EDI templates. The dialog asks for the schema version (GWA) and the template folder
  (AMA). It asks before it replaces files in the template folder.
- Server-side edit locks: showing a file takes its lock, a banner explains when someone else holds it, and
  *Take over…* overrides it after confirmation.
- Completion and checks for the folder's XML files from the platform's language server
  ([ADR 0004](docs/adr/0004-hosted-language-server.md)). The status bar shows *DATAMIMIC LSP: connected / ready / off /
  error*; click it to turn the server on or off for the project, or to check again. After a network change or sleep it
  connects again on its own. Requires JetBrains 2025.2.1+.
- Generate from the project window or a native **DATAMIMIC Generation** Run Configuration. The configuration is local,
  keeps only the platform/project identity and task type, and validates that the opened folder is connected before it
  runs. Each run shows platform status, logs, refresh errors, and preview samples when available; **Stop** requests
  platform cancellation, while closing a view only stops local observation.
- The bottom **Generation Tasks** tool window lists recent platform generation tasks. Select a task to reopen its logs and
  preview samples. Successful tasks also expose **Artifacts**: save one file, open saved text files in the IDE, or
  download every artifact as a ZIP.
- A task in any status can have a comment of up to 500 characters (Platform 4.2.0). The list shows it in a column. Select
  a task to edit the comment below the details. The editor shows the last editor and the edit time. If a save fails, the
  draft stays in the editor. When two people edit the same comment, the last save wins.
  download every artifact as a ZIP. An artifact in a subfolder shows its relative path, such as `xml/order.xml`. **Save /
  Open** asks for a folder and saves a nested artifact into the matching subfolder. The plugin refuses a path that
  leaves the chosen folder, and it asks before it replaces a file.
- **Build Operate curl…** on an XML or JSON artifact builds a `curl` command for the Artifact Operate API (Platform
  4.2.0). Set the task, the rows and their operations. The dialog shows the command and the request body, copies the
  command, and saves `request.json`. The script sets `DATAMIMIC_URL`, `PROJECT_ID` and `TASK_ID` for you. The command reads
  the token from `$PROJECT_TOKEN`. The plugin never writes a token. **Run now** sends the call with the IDE
  session and shows the response.

## Agent guidance

The connected platform owns the agent guidance. During each MCP publication the plugin sends one MCP `initialize`
request with the project token and reads `result.instructions`. The plugin keeps no copy of the text, so the guidance
always matches the platform version.

The plugin writes the text to these files. Before the platform text it adds its own IDE routing lines: use only the
`datamimic_*` MCP tools and no local fallback. The platform text holds every other rule. Each file starts with a marker
comment. The plugin changes or removes only a file with this marker, so it also replaces a user copy that keeps the
marker line.

| Agent | File |
|---|---|
| Junie | `.junie/AGENTS.md`, or `.junie/rules/datamimic.md` when user guidance exists |
| AI Assistant (chat mode) | `.aiassistant/rules/datamimic.md` |

AI Assistant reads this file as a project rule. The rule type is a setting in the IDE, not in the file. You can need to
set the rule type of `datamimic.md` to **Always** in the AI Assistant settings. Not verified: the default type that the
IDE applies to a new rule file.

The plugin never replaces user-owned `.junie/AGENTS.md`, root `AGENTS.md`, `.junie/playbook.md`, user rules or a user
`.aiassistant/rules/datamimic.md`. A file that Git tracks stays unchanged, and the plugin tells you. Legacy
`.junie/guidelines.md` and `.junie/guidelines/` stay untouched and need a manual inclusion. The plugin adds the files to
the local Git exclude. Each publication asks the platform again, so a new platform version reaches the files at the next
publication.

- The platform sends no instructions: the plugin writes no guidance, removes the guidance that it wrote earlier, keeps
  the MCP configuration, and shows a warning.
- The handshake fails, for example by a network error, a time-out or an HTTP error: the plugin keeps the guidance that
  is there, keeps the MCP configuration, and shows a warning.

When the project disconnects or the session ends, the plugin removes the AI Assistant rule, because it holds the
platform text, and that text must not outlive the session. The Junie routing file stays, as ADR 0002 describes.

## Junie and AI Assistant MCP

The token-bearing MCP entry is local, Git-ignored, and removed when the project disconnects. PasswordSafe retains the
short-lived credential for reuse after restart.

Enable **Publish DATAMIMIC MCP configuration for AI Assistant** in **Settings | Tools | DATAMIMIC** for a connected
project. The plugin owns only its `datamimic-platform` entry in `.ai/mcp/mcp.json`, renews it with the project token,
and removes that exact entry when disabled or disconnected. AI Assistant still needs **Automatically enable new and
changed MCP servers** and **Pass custom MCP servers**; this file alone does not prove the MCP is active in a chat.

## Architecture

```mermaid
flowchart TB
  subgraph ide["ide: IntelliJ adapters"]
    TW["Tool windows: projects, tasks, generation results"]
    RC["Run configuration: generation"]
    GL["GenerationLauncher: save, sync, dispatch"]
    FL["File listener, write access, banners"]
    AP["ActiveProject: window notifications, banners"]
    LSP["HostedLanguageServer: LSP API adapter"]
  end
  subgraph core["core: no IntelliJ imports, plain JUnit"]
    HTTP["PlatformHttp and SessionService"]
    PL["ProjectLifecycle: open, activate, close, sign-out"]
    MCP["AgentConnection and McpAccess: agents, tokens"]
    WS["WorkspaceSession: tree, event stream, locks, uploads"]
    SY["ProjectSync and ProjectFolder: three-way sync"]
    GEN[GenerationApi]
    GR["GenerationRun: status, logs, previews, artifacts"]
    CR["CreationService: new files on the platform"]
    AR["ArtifactService: list, download, operate"]
    LS["LanguageService: language server connection"]
    BR["LspBridge: TCP to WebSocket"]
  end
  TW --> GL
  RC --> GL
  AP --> PL
  PL --> WS
  CR --> WS
  PL --> MCP
  ide --> core
  GL --> GEN
  GEN --> GR
  GR --> AR
  PL --> LS
  LS --> BR
  HTTP --> P[("DATAMIMIC Platform")]
  WS --> P
  SY --> D[("Local project folders")]
  BR --> P
```

`core` never imports `com.intellij`; a test enforces it.

## Development

| Task | Command |
|---|---|
| Unit and plugin tests | `./gradlew test` |
| Run an IDE with the plugin | `./gradlew runIde` |
| Package | `./gradlew buildPlugin` |

CI (`.github/workflows/build.yml`) tests and builds pull requests, pushes to `main`, and version tags. The downloaded
`datamimic-plugin.zip` artifact is directly installable with **Install Plugin from Disk**. Non-tag builds use
`<highest-reachable-semver-tag>-dev.<github-run-number>` and are development artifacts, not releases; local builds
default to `0.0.0-dev`. Do not upload either to JetBrains Marketplace. Releasing: add `## [<version>]` to
`CHANGELOG.md`, then push `v<version>`. A tag build uses the exact tag version, renders that complete CHANGELOG section
as the plugin's **What's New** notes, verifies non-empty packaged notes with the expected number of list items, runs
the Plugin Verifier, and publishes a GitHub release with the original versioned distribution ZIP. Marketplace keeps
each uploaded version's notes in its version history; its main **What's New** view shows the latest version.

Manual test against a local platform: start it with `DM_PLATFORM_PUBLIC_URL=http://localhost:3000`, then in the sandbox
IDE open the DATAMIMIC tool window and sign in with `http://localhost:3000` (exactly the public URL).

Diagnostics: the plugin logs to the IDE log (*Help → Show Log*; in the sandbox
`.intellijPlatform/sandbox/*/log_runIde/idea.log`) under `#c.r.d.i.l.HostedLanguageServer` (language server) and
`#c.r.d.i.DatamimicPlatform` (live updates).
