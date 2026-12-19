# 0007 — Module boundaries of the plugin

- Status: Accepted
- Date: 2026-12-18
- Issues: #81 (epic), #82 to #87 (work packages 1 to 6), #88 (this record)

## Context

Epic #81 defines a target architecture. It has one owner for each decision, small public interfaces and typed data.
Work packages 1 to 6 moved the code to this target. The epic gives the target, not the result. This record gives the
result.

The plugin is one Gradle module. Kotlin `internal` and package names do not stop a call between packages. A source scan
in the tests enforces the boundaries instead.

## Decision

### Modules

A module is one of these:

- `core`: the files directly in `core/`. They hold the platform transport and the session.
- `core/<name>`: one folder below `core/`, with its subfolders.
- `ide`: all of `ide/`. The IDE is one module with subfolders for each feature.

In `core/<name>`, `internal` marks the private implementation of the module. In `core`, `internal` marks the helpers of
the transport. All core modules can use them, but the IDE must not.

### Owners and public interfaces

| Module | Owns | Public operations | Public data types |
|---|---|---|---|
| `core` (Platform and Session) | HTTP, WebSocket, wire format, error decoding, sign-in, session validity | `SessionService`: `current`, `login`, `logout`, `expire`. `AccountApi.me`. `ProjectsApi.list`. `parsePlatformInstant`, `DOWNLOAD_TIMEOUT`. | `PlatformOrigin`, `StoredSession`, `PlatformUser`, `PlatformProject`, `PlatformException`, `PlatformErrorCode`, `SessionExpiredException` |
| `core/process` | External commands | `runCommand`, `findOnPath` | `CommandResult` |
| `core/workspace` | Local files, sync, known versions, edit leases, conflicts, uploads | `WorkspaceSession`: `start`, `updates`, `tree`, `refreshTree`, `notice`, `localChanged`, `directoryCreated`, `deleted`, `moved`, `editorShown`, `editorHidden`, `isReadOnly`, `writeAccess`, `requestLease`, `takeOver`, `retryUpload`, `requestSync`, `syncNow`, `unsyncedFiles`, `usePlatformVersion`, `keepLocalVersion`, `restoreMissing`, `deleteMissing`, `isDownloaded`, `beginShutdown`, `dropLeases`. `ProjectFolder`. | `SyncResult`, `SyncIssue`, `WorkspaceUpdate`, `FileNotice`, `WriteAccess`, `UploadFailure`, `StreamState`, `OwnerRelation`, `FolderIdentity`, `FolderClaimException`, `LocalEditor`, `FileTemplate`, `EntryKind`, `UploadFileType`, `UploadStatus`, `DocumentRef` |
| `core/mcp` | MCP credentials, token rotation, agent configuration, renewal timing | `McpAccess.publish`. `AgentConnection`: `publish`, `unregisterAgents` (Project only). `McpRenewalSchedule`. The agents `JunieAgent`, `AiAssistantAgent`, `ClaudeCodeAgent` and `GitIgnore`. `McpInstructions` (the platform guidance). | `McpAgent`, `McpGuidance`, `McpServer`, `Publication`, `McpCredentialStore`, `McpCredentialLock` |
| `core/project` | Open, activate, suspend and close a project; the shared workspaces; the agent lifecycle | `ProjectLifecycle`: `state`, `workspace`, `workspaces`, `prepareOpen`, `abandonOpen`, `activate`, `deactivate`, `refreshAgents`, `signedIn`, `sessionExpired`, `signOut`, `closeAll`, `belongsToOtherPlatform`, `reopenAdmission`, `dispose` | `ProjectState`, `ProjectEvent`, `ProjectWindow`, `OpenPreparation` |
| `core/generation` | Readiness, dispatch, task observation, stop, history, comments, artifacts, Operate | `GenerationService`: `prepare`, `start`. `GenerationRun`: `refresh`, `stop`, `stopState`, `artifacts`, `close`. `ArtifactService`: `list`, `download`, `operate`. `GenerationApi`: `boundTo`, `history`, `updateComment`. `artifactSaveTarget`, `generationErrorText`, `operateCommand`. | `GenerationReadiness`, `GenerationPreparation`, `GenerationStart`, `GenerationSnapshot`, `StopState`, `RunObservation`, `TaskType`, `TaskStatus`, `GenerationTask`, `TaskComment`, `TaskArtifact`, `PreviewContent`, `ArtifactDownload`, `OperateRequest`, `OperateResponse` |
| `core/creation` | Flow definitions (Container), requests and the creation process (Street) | `CreationService`: `templates`, `prepare`, `create`, `pullCreated`. `templateFlows`, `modelFlows`, `migrationFlows` (composition roots only). `withEmbeddedFiles`. Street checks for the Truck: `targetPaths`, `nameProblem`, `sourceProblem`, `embeddedProblem`. | `CreationFlow`, `Field`, `Choice`, `TextInput`, `FileInput`, `CreationRequest`, `CreationPreparation`, `CreationResult`, `FailureReason`, `CreatedFile` |
| `core/lsp` | Language server connection, URI mapping, bridge, retries | `LanguageService`: `state`, `follow`, `reconnect`, `setEnabled`, `close`. `DocumentUris`. | `LanguageState`, `LanguageEndpoint`, `LanguagePlatform`, `LanguageBridge`, `LspLink` |
| `ide` | Actions, dialogs, views, host events, host adapters, composition | Not a library. `ide/DatamimicPlatform.kt` is the composition root. | Not applicable |

The composition root builds the platform API adapters (`WorkspaceApi`, `UploadTaskApi`, `LocksApi`, `GenerationApi`,
`LspApi`, `LspBridge`, `ProjectTokensApi`) and gives them to the core services. It also builds `ArtifactService`
(`DatamimicPlatform.artifacts`). No other IDE file builds them. The Tasks view reads `DatamimicPlatform.generation`
without naming its type.

### Allowed dependencies

```mermaid
flowchart TD
    IDE[ide] --> P[core/project]
    IDE --> W[core/workspace]
    IDE --> G[core/generation]
    IDE --> C[core/creation]
    IDE --> M[core/mcp]
    IDE --> L[core/lsp]
    IDE --> X[core/process]
    IDE --> T[core]
    P --> W
    P --> M
    L --> P
    L --> W
    G --> W
    C --> W
    M --> X
    W --> T
    P --> T
    G --> T
    C --> T
    M --> T
    L --> T
```

### Enforcement

`ModuleBoundaryTest` checks these rules for all modules:

1. Core has no JetBrains dependency (`com.intellij`, `org.jetbrains`).
2. No module uses the `internal` declarations of another module.
3. Each module depends only on the modules in the diagram above.
4. The module dependency graph has no cycles. The package dependency graph also has no cycles.
5. The IDE does not use `WorkspaceApi`, `UploadTaskApi`, `GenerationApi` or `ArtifactService` outside the composition
   root. It does not use `PlatformSessionFence` or `dispatch`.
6. No code outside `core/workspace` uses the Workspace parts `ProjectSync`, `FileSaver`, `LockService` and `FileBases`,
   or the `sync`, `saver`, `locks` and `bases` properties of a session.

The test reads the Kotlin and Java sources.

Each rule also runs on a known bad example. This shows that the scan finds a violation.

The rules of one module stay in its own test: `CreationArchitectureTest`, `GenerationArchitectureTest`,
`ProjectArchitectureTest` and `LanguageArchitectureTest`.

The test reads the sources as text. It resolves imports and fully qualified names to the declared packages. It does not
use a compiler or Konsist. A text scan finds known misuse. It does not prove semantic ownership.

## Consequences

- A new module or a new dependency must change the table in `ModuleBoundaryTest` and this record together.
- A function that the IDE uses must be public in its core module. For this reason, `parsePlatformInstant`,
  `DOWNLOAD_TIMEOUT`, `generationErrorText` and `artifactSaveTarget` became public.
- Operations without a consumer outside their class lost their public visibility: `LanguageService.connect` and
  `disconnect` (now private), `WorkspaceSession.streamState` and `hasPlatformUpdate` (now internal), and
  `DatamimicPlatform.workspace` (now private).
- The root package `ide` does not use its subpackages. The subpackages use the root package. Two package cycles were
  removed in #88:

  | Cycle | Edge that closed it | Change |
  |---|---|---|
  | `core.creation` ↔ `core.creation.street` | `street/CreateFile.kt` used `Field` and `FileInput` | `withEmbeddedFiles` moved to `core.creation`, beside `FileInput`. KDoc links in Street name no `core.creation` class. |
  | `ide` ↔ `ide.editing` | `ActiveProject` called `PlatformEditors.refreshBanners` | `Project.refreshDatamimicBanners` in `ide` calls the IDE API directly. |
  | `ide` ↔ `ide.generation` | `ActiveProjectStartup` called `ensureNativeRunConfiguration` | `NativeRunConfigurationStartup` in `ide.generation` is its own startup activity. |
  | `ide` ↔ `ide.generation` | `PlatformOperations` called `startGeneration` and `RunResults.show` | `PlatformOperations` calls the interface `ToolWindowGeneration`. `plugin.xml` registers `ToolWindowGenerationStarter` from `ide.generation` as its implementation. |

- The Plugin Verifier runs only for a version tag. The epic verification runs it locally on the final commit.

## Exceptions / Deviations

The result differs from the target of #81 in these points:

| Target in #81 | Result | Reason |
|---|---|---|
| Project depends on LSP | LSP depends on Project. `LanguageService.follow` reads `ProjectLifecycle.state`. | ADR 0004. Project does not need to know the LSP. |
| `GenerationService` has `history` and `updateComment` | The Tasks view uses `GenerationApi.boundTo(origin).history` and `updateComment`. It also makes a `GenerationRun` for a selected task. | These calls have no readiness and no session decision. A second layer gives no value now. |
| `ProjectCatalog.listProjects` | `ProjectsApi.list` | One implementation is sufficient. |
| `McpService` | `McpAccess`, `AgentConnection` and `ProjectLifecycle` | WP4 put the agent lifecycle in `ProjectLifecycle`. |
| Folders `core/platform`, `core/session`, `api/`, `model/`, `internal/` | `core` holds Platform and Session. Kotlin `internal` marks the private parts. | Small modules stay simple. |

## Known limits

- After an IDE crash, an agent registration can stay until the token expires (ADR 0002).
- A change of the MCP token role takes effect at the next publication, not at once (#82).
- The platform does not give an atomic snapshot for generation or overwrite protection (#81).

## Verification

- `ModuleBoundaryTest` and the module tests in `./gradlew test`.
- `./gradlew verifyPlugin` for all IDEs in `pluginVerification`.
- A manual test in a running IDE. The comment on #81 records the commit, the results and the limits.
