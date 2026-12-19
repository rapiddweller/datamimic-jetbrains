# 0002 — One active platform project per IDE window

- Status: Accepted
- Date: 2026-09-23

## Context

The platform UI works on one open project at a time, and that project is the scope of its MCP server and hosted LSP.
A JetBrains window could show every project of the account side by side, which leaves no answer to "which project do
the IDE agents in this window work on?".

## Decision

Each IDE window has at most one platform project (`ActiveProject`): the one its folder is a copy of
([ADR 0003](0003-local-project-folder.md)). The folder's `.datamimic/workspace.json` names it, so it survives
restarts and needs no other setting. *Open Project* on another project opens that project's folder in its own
window; a window never switches projects.

```mermaid
flowchart LR
  O["Open Project downloads the folder"] --> J["Write Junie token and routing before IDE open"]
  J --> A["Activate: sync, locks, live updates"]
  A --> T["Project token, 24 h"]
  T --> C["Register Claude Code"]
  X["Window closes"] --> U["Unregister token-based agents"]
  U --> D["Deactivate: release locks; retain the credential until expiry"]
```

- Files, locks, live updates, generation (including its local Run Configurations) and agents of a window belong to its
  project. A window whose folder belongs to another platform than the one signed in stays unconnected and says so.
- Header-based IDE agents reach the platform MCP server with a project access token: the MCP endpoint does not accept
  the session cookie ([ADR 0001](0001-platform-session-auth.md)). PasswordSafe stores credentials by IDE product, platform, account, project, and local setup folder.
  GET responses contain metadata only. Creation sends the highest role allowed by `assignable_token_roles`.
  An empty role list stops setup. A missing local secret requires a replacement.
  The plugin stores the role of each secret. It reuses a secret only when that role is equal to the current role.
  A different role, or a secret without a role, requires a replacement.
  A replaced pending secret stays in the storage as retired. The plugin revokes it with the previous token.
  Renewal starts four hours before expiry. A file lock serializes credential storage and publication for each setup.
  The plugin saves the new secret before publication. It revokes the previous token only after all setup agents receive the replacement.
  Junie preparation retains both secrets until the complete setup succeeds.
  Disconnect removes agent configuration and retains the credential for restart.
  When a configuration file still contains the secret after disconnect, the plugin tells the user to remove it.
  Transient failures retry at most 17 times: 5 minutes, 10 minutes, then 15 minutes per retry.
  The first setup also retries. A success starts a new series of retries.
  An agent registration failure counts as transient. The other agents stay connected.
  Permission failures stop automatic retries. A token that the plugin cannot revoke stays in the storage as retired. The plugin tries again at each complete setup until the token expires.
- Agents get their own client binding, never the IDE's, so their file locks are separate from the editor's.
- Registration, per agent:
  - **Claude Code:** `claude mcp add --scope local` in the project directory. The token stays in the user's Claude
    configuration, not in the repository.
  - **Junie:** before the first IDE open, write the project URL and token headers as the `datamimic-platform` entry
    in `.junie/mcp/mcp.json`. In a project without user guidance, publish the routing as `.junie/AGENTS.md` for the
    supported Junie runtime. With combined root, playbook, or rule guidance, publish `.junie/rules/datamimic.md` instead.
    Exclusive and legacy user guidance is left unchanged and requires manual inclusion. The guidance combines
    Junie-only IDE routing with the `instructions` that the platform sends in its MCP `initialize` result. The plugin keeps no copy of that text.
  - **AI Assistant:** the default-off project setting writes the managed entry to `.ai/mcp/mcp.json` and the same
    guidance to `.aiassistant/rules/datamimic.md`, removes only that exact entry and the plugin-owned rule on disable or
    disconnect, and leaves **Automatically enable new and changed MCP servers** and
    **Pass custom MCP servers** to the user.
- Closing the window or signing out removes token-based registrations, including Junie's managed token entry, before
  revocation. The routing rule remains local. An expired plugin session removes token-based registrations; local edits
  stay in the folder and upload after signing in again. Closing a window disconnects synchronously (at most 10 s).
- If a replacement token cannot be created, agents retain the current valid token and the plugin reports the failure.

### Lifecycle owner

`ProjectLifecycle` (`core/project`) is the only owner of the steps above. It keeps one `ProjectState` for each
platform project. All windows of a project share it, and a counter of windows decides the last close.

```mermaid
stateDiagram-v2
    [*] --> Inactive
    Inactive --> Preparing: Open Project
    Preparing --> Prepared: Folder synced, Junie written
    Preparing --> Inactive: Failure
    Prepared --> Activating: IDE opens the window
    Prepared --> Closing: Open abandoned
    Inactive --> Activating: Window opens an existing folder
    Activating --> Active: Workspace and agents connected
    Activating --> Inactive: Failure, cleanup done
    Active --> Suspended: Session expires
    Suspended --> Activating: Sign in again
    Active --> Closing: Close, sign out, other platform
    Suspended --> Closing
    Closing --> Inactive
```

- Junie has one preparation path. `prepareOpen` writes Junie with `completeSetup = false`. `activate` uses the same
  `AgentConnection`, so the token stays the same and a failed activation removes the Junie entry.
- A window that opens an existing folder writes Junie only after it took the workspace.
- A deliberate sign-out goes through `ProjectLifecycle.signOut`. The session ends only after the agents and the
  workspaces closed.
- Not verified: Junie of a supported version reads `.junie/mcp/mcp.json` in time when the startup activity writes it
  for a reopened folder.

## Consequences

- Agent sessions that are already running pick up a new or renewed token only after a restart. The previous token has
  less than four hours left when the replacement is published, so ongoing sessions are not cut off by renewal.
- While `claude mcp add` runs, the token is visible in the process list to other users of the same machine.
- A crashed IDE leaves registrations behind; their token expires within 24 hours and the next activation overwrites them.
- AI Assistant requires **Automatically enable new and changed MCP servers** and **Pass custom MCP servers** before a
  chat uses the published MCP.
  Junie's current ACP integration does not surface a stable public hook for remote-MCP OAuth authorization, so it uses
  the same temporary project-token lifecycle as Claude Code.
- Unverified: whether Claude Code applies the local scope when started from a subdirectory of the project.

## Exceptions / Deviations

- `.junie/mcp/mcp.json`, `.junie/AGENTS.md`, and `.junie/rules/datamimic.md` are Junie host integration files, not stable
  JetBrains plugin APIs. Recheck them against a real supported Junie version before every release that changes agent
  setup.
- The generic workflow is the `instructions` of the platform's MCP `initialize` result. The plugin is not a second
  policy owner and keeps no copy. Without instructions, the plugin writes no guidance and removes its earlier file. A
  failed handshake keeps the earlier file. The AI Assistant rule goes with the registration, but the Junie routing file
  stays: the AI Assistant rule holds the platform text, which must not outlive the session.

## Verification

- `McpTest`: Junie and AI Assistant configuration ownership, token replacement and removal, routing publication,
  migration of older plugin rules, symlink/tracked-file safety, and the canonical build/dry-run/commit instructions.
- `ProjectLifecycleTest`: open with a reused Junie token, abandoned open, reopen after a restart, failed activation
  after Junie was written, session expiry and new sign-in, sign-out with two windows, sign-in to another platform, and
  close of the last window.
- `AgentConnectionTest`: renewal retries, partial agent failures and reverse cleanup order.
- `ProjectArchitectureTest`: no code outside `ProjectLifecycle` makes an agent connection, keeps workspaces, publishes
  a token or signs out.
- `AgentDiscoveryTest`, `AgentVfsTest`, and `AiAssistantSettingsTest`: pre-open publication, IDE file refresh, and the
  default-off project setting.
- Manual release check: open a fresh DATAMIMIC project and start new Junie and AI Assistant chats; existing chats may
  cache earlier MCP and guidance state.

## Create-only credential delivery

```mermaid
flowchart TD
  A[Read access and token metadata] --> B{Local secret usable?}
  B -->|Yes| E[Publish to setup agents]
  B -->|No| C[Create PAT with an allowed role]
  C --> D[Save pending secret in PasswordSafe]
  D --> E
  E -->|Success for all agents| F[Save active secret]
  F --> G[Revoke the previous token]
  E -->|Failure| H[Keep both secrets]
  F -->|Storage failure| I[Keep published binding and pending secret]
  H --> J[Bounded retry for transient errors only]
```
