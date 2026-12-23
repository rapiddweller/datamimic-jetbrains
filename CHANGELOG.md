<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# DATAMIMIC Changelog

## [Unreleased]

- Tell the user when the platform no longer has the project of a local folder. Before, the folder stayed on the disk without a message, and an open window only said that the platform "refused live lock updates". Now the plugin compares the folders under `~/DATAMIMIC` with the project list after a sign-in, when the tool window loads, and when an open window gets 403 or 404. For a project that is not in the list, it asks the platform for the project. Only a 404 (deleted) or a 403 (no access) counts.
- Show one notification after a sign-in for all local copies whose project is gone, with *Clean Up Local Copies…*, *Don't Show Again* and the reveal action for the folder of the platform. The reveal action opens the folder in the file manager. Its name comes from the system, such as *Reveal in Finder* on macOS. The notification names five copies at most; the tool window and the clean-up list all of them. An open window shows one notification for its own project, with *Move to Trash…*, *Don't Show Again* and the reveal action. *Don't Show Again* stops the notification for these copies, also after an IDE restart. The tool window still lists them under *Not on the platform*.
- Show the state of each project in the DATAMIMIC tool window: not downloaded, downloaded, or opening (the project of this window), and the number of files that are not on the platform. For a closed copy, the plugin knows only the local side, so the row says "no local changes", not "synced". Copies whose project is gone show first, in the group *Not on the platform*. The project of this window comes next, then the downloaded projects, then the projects that are not downloaded.
- Add *Download* to the tool window. It downloads a project into its folder under `~/DATAMIMIC` without a window and without agents. The folder syncs again when you open it.
- Add *Delete Local Copy…* and *Clean Up Local Copies…* to the tool window. They list the files that are not on the platform, close the windows of the folder, and move it to the system Trash. The project stays on the platform. The clean-up selects only the copies whose project is gone and whose notification is on; you select the others yourself. When the system has no Trash, the plugin keeps the folder.
- Stop the sync retries and the live updates of an open project that the platform no longer has. The local files stay. Before, each save started a sync pass that failed again.
- Stop the live updates when the platform answers 404 for a project. Before, the plugin tried to connect again without end.

## [0.8.1]

Use the new plugin icon, and describe the agent tools of DATAMIMIC Platform 5.0.

- Use the new plugin icon: three connected gears on a dark tile.

### Agent tools with DATAMIMIC Platform 5.0

The plugin connects Junie, AI Assistant and Claude Code to the MCP server of the platform. With Platform 5.0, the agents get these tools. The tools that an agent sees depend on the enabled capabilities and on your project role.

- **Project files:** list, search and read the project files. Create, update, move and delete plain files. An agent takes over a file lock only after you confirm it.
- **Data sources:** list the environments, read database metadata, and scan object storage and MongoDB sources. The agent gets the structure only, not the values or the credentials.
- **Model authoring:** read a model overview, field references and relationships, and look up the DATAMIMIC XML capabilities, references and schema. Check a candidate change statically before the build.
- **Build and commit:** the platform builds a change on a worker and checks it against the expectations in `acceptance/build.json`, for example `field_absent` and `unique`. Only a build that passes can be committed. A build that waits more than two minutes for a free worker ends as `queue_expired`. A build whose worker stops ends as `worker_lost`.
- **ML models:** a build lists the ML models that a model samples (`sampled_models`). The agent pins each model with `modelFingerprint` before the commit.
- **Generation runs:** start a run only with your consent to unknown external writes. Read the status, cancel the run, list the artifacts, read XML and JSON artifacts, and check a CSV artifact for absent fields, unique values and required values.
- **Environment check:** test a saved environment without changing it.
- **Agent guidance:** the platform sends the rules for these tools in the MCP `instructions`. The plugin writes them to `.junie/AGENTS.md` and `.aiassistant/rules/datamimic.md` (since 0.8.0).

## [0.8.0]

Take the agent guidance from the connected platform, give AI Assistant chat a project rule, and make sync, generation and agent cleanup report what happened.

- Ignore a token role that the plugin does not know. Before, one unknown role from the platform stopped the MCP connection of every agent.
- Take the agent guidance from the connected platform. The plugin reads the `instructions` of the MCP `initialize` result and writes them to `.junie/AGENTS.md` (or the Junie rule) and to `.aiassistant/rules/datamimic.md`. Before, Junie got a text that the plugin packaged. It named tools that the platform no longer has, such as `datamimic_build_model`, and it missed newer rules. AI Assistant chat got no guidance. The plugin removes the packaged text. When the platform sends no instructions, the plugin writes no guidance, removes the guidance that it wrote earlier, and shows a warning. When the handshake fails, the plugin keeps the earlier guidance and shows a warning. Each publication reads the instructions again.
- Add the project rule `.aiassistant/rules/datamimic.md` for AI Assistant. You can need to set its rule type to **Always** in the AI Assistant settings. Not verified: the default rule type of the IDE.
- Replace the MCP token when the project role changes. Before, the plugin continued to publish a token with the earlier role until the token was near its expiry. A secret that an earlier version stored has no role, so the plugin replaces it once.
- Tell the user when a disconnect leaves a token in an agent configuration. This occurs when the file is a symbolic link, when Git tracks it, or when it changed after the plugin wrote it. Before, the plugin kept the file without a message. The same message now also shows when the cleanup after a failed project open fails.
- Do not start a generation when the sync before it fails or does not finish. Before, the run started without a warning, also when the platform had old files. Now the dialog *Generation Not Started* tells the reason. The sync can take 60 seconds; an upload that takes longer than 15 seconds shows in the confirmation.
- Show each file that is not on the platform with its issue before a generation: a conflict, an upload that is not confirmed, a file deleted here, or a failed sync. Before, the dialog showed conflicts and uploads only. The dialog lists 20 files and counts the others.
- Prepare a generation again when a file gets a new issue or the session changes while the confirmation is open. The answer of the user then applies to the files that the run uses.
- Remove the Junie configuration when a window cannot connect its project, for example because another IDE syncs the folder. Before, the configuration kept a valid project token until it expired.
- Write the Junie configuration once when a window opens a project folder. Before, the window wrote it a second time outside the agent connection.
- Close the agents and workspaces of all projects before a sign-out ends the session. One project lifecycle now opens, activates and closes each project.
- Tell in the console of a DATAMIMIC run configuration when the generation did not start, for example after *Cancel* in the confirmation. Before, the console showed "Starting … generation…" after the process ended.
- Send a stop of a generation task only once, and only when the platform lists the task as queued or running. Before, the plugin also sent a stop for a task that was finishing, had ended, or was not listed yet, and the platform then deleted that task. A second view of the same task also sent a second stop.
- Disable **Stop** for a task that is not queued or running, and after a stop request until the task ends. A stop of a task that was just started waits up to 10 seconds until the platform lists it. When the plugin does not send the stop, the *Errors* tab tells the reason.
- Show the task ID when the platform still works on new files after the wait. Before, the notice named only the files.
- Tell the user to check the project when the connection fails after an upload request was sent. The platform can have received the request, and its task can still create or replace files. Before, the plugin showed a failure.
- Return to the creation dialog when you cancel before the plugin sends the upload request. Before, the plugin said that the platform was still working, but it had sent nothing.
- Connect the language server when the project is active, and disconnect it when the project closes or the session expires. The status bar shows *not connected* with the reason, for example for a folder of another platform, and *refused* when the platform denies the access. A network error at the start now retries. A failed turn on or turn off shows an error and keeps the state.

## [0.7.0]

Make models from files, migrate GWA and AMA files, and work with nested artifacts, task comments and the Operate API.

- Generate a DATAMIMIC model from a JSON, XML or CSV file: choose *New > DATAMIMIC Model from File…* and select the file. The file can be anywhere on the disk. For a CSV file the dialog detects the delimiter and lets you change it, because the platform does not detect it. The platform writes the model, and with the template flow also a template, into the selected folder. The plugin asks before it replaces existing files, and the model opens when it is ready.
- Migrate GWA and AMA files: choose *New > DATAMIMIC Migration…* and select an `.xlsm` workbook or an `.ama` archive. The dialog asks for the schema version (GWA) or the `.ini` file and the template folder (AMA). The plugin asks before it replaces files in the template folder, and the result opens when it is ready.
- Show artifacts in subfolders. The artifact list shows the relative path, such as `xml/order.xml`, with the size. Before, one nested artifact made the whole list fail with "The platform returned invalid artifact metadata." You can download a nested artifact, and the ZIP download is unchanged. The plugin reads the exact `path` from Platform 4.2.0, so a name with a space or a special character keeps its form.
- Save a nested artifact into the matching subfolder. **Save / Open** asks for a folder and puts the file below it. The plugin asks before it replaces a file. A flat artifact keeps the save dialog. The plugin refuses an unsafe path: an empty, `.` or `..` segment, a backslash, a control character, or more than 32 segments. It also refuses a path that leaves the chosen folder, for example through a symbolic link.
- Add a comment to a generation task. The **Generation Tasks** list shows the comment in a column next to each task. Select a task to edit its comment below the details. The editor shows the length as `n/500`, the last editor and the edit time. Comments need Platform 4.2.0.
- The **Save** button of the comment editor is disabled while the text is unchanged. The plugin trims the text before it sends it. A blank text removes the comment. If a save fails, the draft stays in the editor and the editor shows the error. A draft also stays when you select another task and come back.
- Build a `curl` command for the Artifact Operate API. Select an XML or JSON artifact and choose **Build Operate curl…**. Choose the task (the selected task or `latest`), the action for an operation without a match, and the rows with their operations. A helper builds each operation from the list of the platform reference.
- The **Build Operate curl** dialog shows the command and the request body at once. **Copy** copies the command, and **Save as request.json…** saves the body. The command reads the token from `$PROJECT_TOKEN`. The plugin never writes a token into the command, the clipboard, a file or the log.
- **Run now** in the same dialog sends the call with the session of the IDE and shows the response. It needs no token. The Operate API needs Platform 4.2.0.

## [0.6.0]

Create typed DATAMIMIC files from the IDE, and keep the language server connected.

- Create DATAMIMIC files from the platform's templates: *New > DATAMIMIC File…* in the Project view. The dialog lists the file types that the platform offers, and typing in the list jumps to a match. The new file opens with its example content.
- Fixed: the language server connects again on its own after a network change or sleep. The status bar shows *reconnecting* meanwhile.
- Fixed: an older read of the project's file list no longer replaces a newer one, so new platform files reach the local folder reliably.
- Fixed: the DATAMIMIC icon was too large in menus. It has a 16x16 version now.

## [0.5.0]

Generation history, previews, and artifacts are now first-class IDE workflows, with automatic project-scoped Junie
MCP access and a cleaner task UI.

### Features

- Browse generation task history and reopen status, logs, preview samples, and artifacts from successful tasks.
- Save individual artifacts, open saved text files in the IDE, or download all artifacts as a ZIP.
- Connect Junie to the active project's MCP server with a short-lived project access token created from the existing
  platform session, renewed automatically, and kept in local Git-ignored configuration.
- Add default-off, project-scoped AI Assistant MCP publication in `.ai/mcp/mcp.json`; it preserves user entries and
  removes only the exact managed entry on disable or disconnect.

### Improvements

- Show artifacts in results from native **DATAMIMIC Generation** Run Configurations as well as in task history.
- Consolidate preview samples into one selectable Preview tab, rename the tool window to **Generation Tasks**, and use
  distinct native icons plus a compact gears-only plugin logo.
- Keep newly accepted tasks visible while the platform persists them, and prevent artifact saves from overwriting
  concurrent IDE edits.
- Keep Junie on project-scoped DATAMIMIC MCP tools, give it the canonical capability/build/bounded-dry-run/commit
  authoring loop, and leave data generation as an explicit user action.

### Fixes

- Fix generation task history with the Platform 4.0.1 task API and show useful validation details for rejected
  requests.
- Refresh plugin-managed Junie files in the IDE after registration, renewal, and cleanup.
- Publish Junie steering through the guidance path used by the supported runtime without overwriting user guidance.
- Recognize and safely migrate full guidance generated by earlier development builds instead of reporting it as user-owned.
- Ignore Junie's transient `.output.json` scratch file so it cannot block a generation run after the agent removes it.
- Make the development artifact downloaded from GitHub Actions directly installable in JetBrains IDEs.

## [0.4.0]

- Browse paginated generation task history and reopen task status, logs, and preview samples.
- View artifacts from successful tasks; save individual files, open text files in the IDE, or download all artifacts
  as a ZIP.
- Keep newly accepted tasks observable until the platform persists them, and prevent artifact saves from overwriting
  concurrent IDE edits.

## [0.3.0]

- Show live platform generation status and logs, surface refresh and stop errors, and show product preview samples
  when available; stopping requests platform cancellation.
- Add a local native **DATAMIMIC Generation** Run Configuration for each opened DATAMIMIC project. It supports the
  platform task types and uses the same save, sync, warning, and dispatch path as the project-window action.
- Give every non-tag CI artifact a traceable SemVer version based on the latest release tag and GitHub run number.

## [0.2.1]

- Keep project opening alive when the Welcome screen closes, so the IDE no longer returns to Welcome.
- Route Junie project requests through DATAMIMIC MCP and stop instead of falling back to local project tools.

## [0.2.0]

- Open DATAMIMIC projects from the Welcome screen and File | Open, including sign-in and project selection without an already open project.
- Failed sign-in retains entered values for retry and logs the failure reason to the IDE log.
- Supports JetBrains IDEs from 2024.2 onward; the optional language-server integration requires 2025.2.1+.
- Reuse local folders safely after project renames, reject occupied or ambiguous locations, and prevent concurrent sync of one folder.
- Keep sync state unchanged after failed local writes, reconnect live updates after transient failures, and clean up workspaces reliably during shutdown.
- Write a project-level DATAMIMIC MCP entry for Junie and protect its token-bearing configuration from Git.

## [0.1.0]

First public version. Requires a DATAMIMIC Enterprise Platform.

- Sign in, browse projects, and open a platform project as a synced local project.
- Edit locks, conflict banners, and live updates from the platform.
- Completion and checks from the platform's language server, with a status bar switch.
- Data generation with log and preview; MCP access for IDE agents.
