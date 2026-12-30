# OwnClaw — Architecture Design Document

**Version**: 0.3  
**Date**: 2025-07-12  
**Status**: Active development — reactive agent loop implemented

---

## 1. Vision

OwnClaw is an autonomous, self-learning AI agent system built around a **dual-LLM architecture**:

- **Cloud LLM (Orchestrator)** — a large cloud LLM (Anthropic by default, or OpenAI) that **always** drives the main agent loop: reasoning, planning, deciding which tools to call, and evaluating results. The cloud LLM is the "brain" — it sees every message, makes every decision, and owns the Think→Act→Observe loop.
- **Local LLM (Executor)** — a small local LLM (7-14B via Ollama, e.g. qwen2.5:14b) that executes **delegated multi-step plans**. The cloud LLM can issue a `delegate` action with a structured plan (goal, ordered steps, checkpoints), and the local LLM executes it autonomously in a mini agent loop, returning consolidated results.
- **SkillRunner** — the execution engine that runs Python skill scripts in sandboxed environments (a bubblewrap jail on Linux once bubblewrap is installed, docker for skills with system packages, a plain child process on Windows).

The core innovation is the **cloud-as-orchestrator, local-as-executor** pattern: the cloud LLM makes all high-level decisions and can offload routine multi-step work to the local LLM via structured delegation plans. This gives the system cloud-grade reasoning while leveraging local compute for bulk execution. The local LLM is also the fallback: with local only chosen (the owner's default, or a chat's own), with no cloud configured, or when a task's cloud model cannot be reached (no internet, a rejected key, no credit, an outage the retries did not outlast), the local LLM runs the task itself, best effort.

The system supports **multiple users**, each with isolated profiles, credentials, skill libraries, and conversation state.

> **Architecture evolution note**: The original design (v0.1–v0.2) described a "Mentor/Executor" model where the local LLM classified tasks, matched skills, and decided when to escalate to the cloud "Mentor" for planning. This has been replaced by a **reactive agent loop** where the cloud LLM always orchestrates, using a Think→Act→Observe cycle. The `delegate` action replaces the old `local_llm` action, providing structured plan-based delegation instead of free-form local LLM conversations. Some sections of this document still reference the original design terminology.

### Design Principles

1. **Cloud tokens are precious** — every cloud LLM call must be justified and compressed
2. **Local compute is free** — offload everything possible to the local Executor
3. **Skills compound** — every new skill learned makes the system more capable over time
4. **Security by isolation** — credentials and execution happen in sandboxed environments
5. **Multi-user from day one** — no single-user assumptions in the architecture
6. **Observe everything** — every decision, token spend, and skill execution is logged and user-visible
7. **Chat-centric UX** — the user sees concise status messages in the conversation, not a separate dashboard
8. **Skills are generic** — the system must handle any arbitrary task without foreknowledge of it.
   Skills are the execution primitive; the planning loop figures out how to accomplish goals
   dynamically. Never hardcode task-specific knowledge into prompts.

### Prompt Design Rules (CRITICAL — read before touching any prompt)

These rules exist to keep OwnClaw generic and prevent regressions where a "fix" for one
scenario breaks the system's ability to handle all others.

- **Prompts describe the mechanism, not the task.** System prompts tell the LLM what it
  *is* and what *tools* it has. They do NOT contain knowledge about specific technologies,
  APIs, or how to solve particular classes of problem. That knowledge belongs in skills.

- **Nothing is pre-injected.** Not config values, not service URLs, not platform hints beyond
  what is universally true at plan time (OS name, shell, current datetime). If a task requires
  knowing the deployment environment (e.g. what URL is the local LLM running at), the plan
  uses `get_system_info` as a first step — a Python skill that reads `application.yaml` from
  disk and returns the facts. Every piece of context is earned by executing a skill, never
  handed to the planner for free.

- **The planning loop is the intelligence, not the prompt.** When a step fails, the
  completeness evaluator + follow-up planner figure out what to try next. If they can't
  figure it out alone, the Mentor requests a new skill be auto-generated. Correct failures
  at the loop level, not by pre-programming the answer into the system prompt.

- **PromptStrategies is the right place for domain guidance.** If guidance is truly
  needed for a class of tasks (web scraping, email, etc.), it goes into `PromptStrategies`
  as a named strategy, injected only when that domain is detected — never always.

---

## 2. System Overview

### 2.1 Component Roles

| Component | What it is | What it does | Runs on |
|-----------|-----------|-------------|---------|
| **AgentLoop** | Main agent loop | Drives the Think→Act→Observe cycle: cloud LLM reasons, picks an action, system executes it, result feeds back | Java (Spring Boot) |
| **ThinkingEngine** | Prompt builder + LLM caller | Builds system/user prompts, calls the selected LLM provider, parses structured JSON responses | Java |
| **LlmRouter** | Provider selector | Selects the cloud LLM; the local LLM when local-only is on, no cloud is configured, or the task's cloud could not be reached | Java |
| **LocalExecutor** | Delegation executor | Receives structured `DelegationPlan` from cloud, runs a mini Think→Act→Observe loop using local LLM to execute the steps | Java + Ollama |
| **ToolRegistry** | Tool dispatcher | Registers all available tools (skills, shell, file ops, etc.), dispatches tool calls from the agent | Java |
| **SkillRunner** | Skill execution engine | Runs Python skill scripts in a bubblewrap jail (SkillJail), or docker for system packages; manages I/O | Java + Python |
| **Cloud LLM** | Orchestrator | Reasons about tasks, decides actions, creates delegation plans, evaluates results | Cloud API (Anthropic, or OpenAI) |
| **Local LLM** | Executor | Executes delegated multi-step plans autonomously, returns consolidated results | Ollama (qwen2.5:14b) |

**Key architectural rule**: The cloud LLM orchestrates the main loop. The local LLM is used when the cloud issues a `delegate` action with a structured plan, or runs the loop itself as a degraded fallback (§4.7).

### 2.2 Architecture Diagram

```
┌────────────────────────────────────────────────────────────────────────┐
│                       OwnClaw Core (Java / Spring Boot)                │
│                                                                        │
│  ┌──────────────┐  ┌────────────────┐  ┌──────────────────┐           │
│  │  Telegram Bot │  │ WebUI (WS+HTTP)│  │ REST API         │           │
│  │  (per-user    │  │ (per-user       │  │ (future/         │           │
│  │   sessions)   │  │  sessions)      │  │  integrations)   │           │
│  └──────┬───────┘  └───────┬────────┘  └────────┬─────────┘           │
│         │                  │                     │                     │
│         └──────────────┬───┴─────────────────────┘                     │
│                        ▼                                               │
│  ┌──────────────────────────────────────────────────┐                  │
│  │               User Session Manager                │                  │
│  │  (auth, profile lookup, rate limiting, routing)   │                  │
│  └──────────────────────┬───────────────────────────┘                  │
│                         ▼                                              │
│  ┌──────────────────────────────────────────────────┐                  │
│  │               AgentLoop (Main Agent Loop)         │                  │
│  │                                                   │                  │
│  │  Reactive Think→Act→Observe cycle:                │                  │
│  │  1. ThinkingEngine builds prompt + calls Cloud LLM│                  │
│  │  2. Cloud LLM responds with a JSON action         │                  │
│  │  3. AgentLoop dispatches action to ToolRegistry   │                  │
│  │  4. Observation (result) feeds back into next turn│                  │
│  │  5. Repeat until Cloud LLM emits "answer" action  │                  │
│  │                                                   │                  │
│  │  Special actions:                                 │                  │
│  │  • "delegate" → LocalExecutor (structured plan)   │                  │
│  │  • "skill_create" → generates new Python skill    │                  │
│  │  • "answer" → final response to user              │                  │
│  └────────┬─────────────┬───────────────────────────┘                  │
│           │             │                                              │
│   ┌───────▼───────┐  ┌─▼────────────────────────────────────────┐     │
│   │  Cloud LLM     │  │  LocalExecutor (Ollama)                   │     │
│   │  (Orchestrator) │  │                                          │     │
│   │                │  │  Receives DelegationPlan from cloud:      │     │
│   │ Providers:     │  │  • goal: what to accomplish               │     │
│   │ • OpenAI       │  │  • steps: ordered [{description,          │     │
│   │ • Anthropic    │  │           tool, params}, ...]             │     │
│   │                │  │  • checkpoints: verification points       │     │
│   │ Always drives  │  │  • tools: the skills it needs             │     │
│   │ main loop.     │  │                                          │     │
│   │ Decides ALL    │  │  Runs mini Think→Act→Observe loop         │     │
│   │ actions.       │  │  using local LLM (qwen2.5:14b).          │     │
│   │                │  │  Returns consolidated results to cloud.   │     │
│   └───────────────┘  └──────────────────────────────────────────┘     │
│                                                                        │
│  ┌──────────────────────────────────────────────────┐                  │
│  │              ToolRegistry + Skills                │                  │
│  │                                                   │                  │
│  │  ┌─────────────┐ ┌────────────┐ ┌─────────────┐  │                  │
│  │  │  Built-in    │ │  Python    │ │  MCP Bridge │  │                  │
│  │  │  tools       │ │  Skills    │ │  tools      │  │                  │
│  │  │  (shell,     │ │  (sandbox) │ │             │  │                  │
│  │  │   file,      │ │            │ │             │  │                  │
│  │  │   http...)   │ │            │ │             │  │                  │
│  │  └─────────────┘ └────────────┘ └─────────────┘  │                  │
│  └──────────────────────┬───────────────────────────┘                  │
│                         ▼                                              │
│  ┌──────────────────────────────────────────────────┐                  │
│  │             Skill sandbox (SkillJail)             │                  │
│  │                                                   │                  │
│  │  Linux:   bubblewrap jail, host read-only         │                  │
│  │  Packages: docker (system_packages)               │                  │
│  │  Windows: plain child process (dev mode)          │                  │
│  │                                                   │                  │
│  │  • Credentials: stdin, then the skill's own env   │                  │
│  │  • Per-skill venv with pip dependencies           │                  │
│  │  • Network: the host's                            │                  │
│  │  • Stall timeout: killed after N s silent         │                  │
│  │  • I/O: JSON params → stdout result + progress    │                  │
│  └──────────────────────────────────────────────────┘                  │
│                                                                        │
│  ┌───────────────┐ ┌────────────────┐ ┌──────────────────────┐        │
│  │ User Profiles  │ │ Credential     │ │ Conversation Store   │        │
│  │ (H2/SQLite)    │ │ Vault          │ │ (H2, compressed)     │        │
│  │                │ │ (encrypted)    │ │                      │        │
│  └───────────────┘ └────────────────┘ └──────────────────────┘        │
│                                                                        │
│  ┌──────────────────────────────────────────────────┐                  │
│  │              Event Log (Observability)             │                  │
│  │  • Task traces (decisions, durations, outcomes)   │                  │
│  │  • Token usage per task/user                      │                  │
│  │  • Skill execution logs                           │                  │
│  │  • Streamed to user chat as concise status msgs   │                  │
│  └──────────────────────────────────────────────────┘                  │
└────────────────────────────────────────────────────────────────────────┘
```

---

## 3. Task Queue & Concurrency

### 3.1 The Ollama Bottleneck

The local model runs on one Ollama server, and its GPU is the scarce resource. The task queue runs tasks one at a time per lane: one lane by default, so queued tasks -- and their local calls -- never overlap; with `separate-background-lane` on, a background task runs beside an interactive one, and both can call Ollama. Work outside the queue (an agent run from the ops or debug API, the ops Ollama probe, the setup benchmark) can call it beside a task. Nothing else serializes local calls: the Ollama server decides whether requests that arrive together run side by side or one after the other.

### 3.2 Queue Design

```
┌──────────────────────────────────────────────┐
│                 Task Queue                    │
│                                              │
│  Priority Levels:                            │
│  P0 — Interactive user waiting (classify,    │
│        skill-match)                          │
│  P1 — Plan execution (Executor following     │
│        Mentor's plan)                        │
│  P2 — Background (scheduled cron tasks,      │
│        cleanup)                              │
│                                              │
│  Fairness:                                   │
│  • Round-robin across users at same priority │
│  • No user can hold >N consecutive slots     │
│  • Starvation timeout: P2 promoted after Xs  │
│                                              │
│  Queue Item:                                 │
│  {                                           │
│    task_id, user_id, priority,               │
│    type: "inference" | "skill_exec",         │
│    payload, callback,                        │
│    enqueued_at, deadline                     │
│  }                                           │
│                                              │
│  Key rule: skill_exec (SkillRunner) does NOT │
│  need Ollama — runs concurrently with infer. │
│  Ollama decides how many inferences run.     │
└──────────────────────────────────────────────┘
```

### 3.3 Concurrency Rules

| Operation | Needs Ollama? | Can run in parallel? |
|-----------|:---:|:---:|
| Executor: a delegation's steps | Yes | One task per queue lane |
| Local model: summary of a private result | Yes | One at a time, and only while no task's work is on the local model |
| Mentor: plan/review | No (cloud API) | Yes (independent) |
| SkillRunner: execute script | No (Python process) | Yes (multiple sandboxes) |

**This means**: with the background lane on, while one task waits on the local model, the other can be running a skill or waiting on a cloud call. The queue runs one task per lane. The local model's summaries of an attended task's private results are background work (`LocalLane`): written one at a time, after their task has ended too, and a summary under way makes way for a task's local work and is written again afterwards. Nothing else serializes local calls: the Ollama server decides how many of its own inferences run at once.

**Messages while a task runs.** A chat task (web chat, Telegram, an ops chat turn; never a scheduled or `/bg` run) has an inbox while it runs, keyed by its user and chat. A message the owner sends in that chat from where the task was asked -- the one place its answer goes -- goes to it (`TaskQueue.send`): its row is saved first, as always, and the task reads it before its next step -- after a delegation under way has returned -- as a turn of its own in the prompt, in its place, so the prompt only grows at its end; the chat records that the task read it, and it is not counted as one of the task's steps. A message sent with Queue (`/queue <message>`), one sent in another chat, and one the task does not take (`Inbox.offer`: from another channel, or with files) run as tasks of their own after the work ahead of them; after one the task does not take, so does everything sent in that chat until the task ends, so nothing sent later is read before it. Each message takes its place in the queue when it is sent. When the task ends, however it ends, what it did not read is queued then, each in that place, each a task answering its own row; the inbox closes under the lock its offers take, before it is unregistered, so each message is read or queued, once, in the order sent.

### 3.4 Async & Long-Running Tasks

Not all tasks complete within a single request-response cycle. The queue supports:

| Task Type | Example | Behavior |
|-----------|---------|----------|
| **Immediate** | "What time is it in Tokyo?" | Executor handles, responds inline |
| **Short task** | "Email John the notes" | Queue → plan → execute → respond (seconds) |
| **Long-running** | "Download this 2GB dataset" | SkillRunner starts, user gets "⏳ Started download...", completion notification later |
| **Deferred** | "Remind me in 2 hours" | Stored in scheduler, fires later |
| **Scheduled** | "Backup my notes every night at 3am" | Cron entry, executes on schedule, results posted to chat |
| **Continuous** | "Monitor email and forward from John" | Persistent skill with webhook/polling, runs until stopped |

**Task state machine**:
```
QUEUED → PLANNING → EXECUTING → REVIEWING → COMPLETED
                  ↘ WAITING_USER (needs input)    ↗
                  ↘ FAILED → RETRYING ────────────┘
                  ↘ DEFERRED (scheduled for later)
```

Long-running tasks emit periodic progress messages to the user's chat:
```
⏳ Starting backup...
📁 Compressing files (3/7)...
📁 Compressing files (7/7)...
☁️ Uploading to S3 (45%)...
✅ Backup complete. 2.3GB uploaded in 4m12s.
```

---

## 4. Dual-LLM Communication Protocol

> **Architecture change (v0.3)**: This section has been rewritten to reflect the current **cloud-as-orchestrator** architecture. The original v0.2 design used a confidence-based routing model where the local "Executor" LLM classified tasks and decided when to escalate to the cloud "Mentor." That model has been replaced with a simpler, more reliable design: the cloud LLM **always** drives the main agent loop, and the local LLM only executes structured delegation plans.

### 4.1 Core Principle: Cloud Orchestrates, Local Executes

```
                    User message
                         │
                         ▼
              ┌─────────────────────┐
              │  ThinkingEngine      │
              │  builds prompt +     │
              │  calls Cloud LLM    │
              └──────────┬──────────┘
                         │
              Cloud LLM responds with
              a JSON action:
                         │
         ┌───────────────┼───────────────┐
         │               │               │
    tool call        delegate         answer
    (direct)     (to local LLM)    (final response)
         │               │               │
         ▼               ▼               ▼
    ToolRegistry    LocalExecutor    Return to user
    executes it     runs plan with
                    local LLM
         │               │
         └───────┬───────┘
                 ▼
           Observation
           feeds back
           into next
           Think cycle
```

**Key rules**:
- The cloud LLM sees **every** message and makes **every** decision in the main loop
- The local LLM is **never** called directly in the main loop — only via `delegate`
- `LlmRouter.selectProvider()` returns the cloud provider; the local provider only as the fallback of §4.7
- All tools except `skill_create` are available to the local LLM during delegation

### 4.2 The Agent Loop (Think → Act → Observe)

The main agent loop (`AgentLoop.java`) runs a reactive cycle:

```
┌──────────────────────────────────────────────────────────┐
│                    AgentLoop                              │
│                                                          │
│  1. Build messages: system prompt + conversation history │
│     + last observation                                   │
│  2. Call Cloud LLM via ThinkingEngine                    │
│  3. Parse JSON response → action + params               │
│  4. If action == "answer" → return response to user      │
│  5. If action == "delegate" → LocalExecutor.execute()    │
│  6. If action == tool call → ToolRegistry.execute()      │
│  7. Record observation (tool result or delegation result) │
│  8. Go to step 1                                         │
│                                                          │
│  Max iterations: configurable (default 25)               │
│  The task's whole chat, every message whole              │
│  Prompt caching for Anthropic (CACHE_BOUNDARY_MARKER)    │
└──────────────────────────────────────────────────────────┘
```

### 4.3 The `delegate` Action

When the cloud LLM determines that a task involves multiple routine steps that don't require cloud-grade reasoning, it can delegate work to the local LLM via a **structured delegation plan**.

**Action format** (as emitted by cloud LLM):
```json
{
  "action": "delegate",
  "params": {
    "goal": "Find all Python files in the project and count lines of code",
    "steps": [
      {
        "description": "List all .py files recursively",
        "tool": "shell",
        "params": {"command": "find . -name '*.py' -type f"}
      },
      {
        "description": "Count lines in each file",
        "tool": "shell",
        "params": {"command": "wc -l $(find . -name '*.py' -type f)"}
      }
    ],
    "checkpoints": ["Verify files were found before counting"],
    "tools": "shell"
  }
}
```

**DelegationPlan record** (`DelegationPlan.java`):
```java
public record DelegationPlan(
    String goal,
    List<Step> steps,
    List<String> checkpoints,
    List<String> tools
) {
    public record Step(
        String description,
        String tool,
        Map<String, Object> params
    ) {}
}
```

**Who does the rest.** Exact `calls` are run by code and their results go back to the cloud, so a task of many calls returns to it each time. From the cloud's third step on, the loop compares what its latest step cost with how long a call to the local model takes now (`local_call` events: the median of the last day), an hour of waiting being worth $5 (`AgentLoop.WAITING_HOUR_USD`). While coming back costs more, a delegation without a `goal` is sent back to be given one, and the local model carries on from the calls' results; sent again without one it runs, and the task is asked no more. A slow, failing, busy or not yet measured local model, a cheap chat, a repair, or private data already read leaves the cloud to go on as before. In such a delegation a silent local model is given up once its silence, beyond the time its prompt takes to read, has cost what the task has cost in the cloud so far; the cloud then gets the skills.

### 4.4 LocalExecutor — Mini Agent Loop

`LocalExecutor.java` receives a `DelegationPlan` and executes it using the local LLM (Ollama qwen2.5:14b) in a self-contained mini agent loop:

```
┌──────────────────────────────────────────────────────────┐
│                    LocalExecutor                          │
│                                                          │
│  Input:  DelegationPlan + AgentContext                   │
│                                                          │
│  1. Build executor system prompt:                        │
│     - Plan goal + ordered steps                          │
│     - Available tools (all except skill_create)          │
│     - Rules: follow the plan, use checkpoints,           │
│       emit "done" when finished                          │
│                                                          │
│  2. Mini Think→Act→Observe loop (local LLM):             │
│     a. Call local LLM with plan context + history        │
│     b. Parse response → tool call or "done" signal       │
│     c. If tool call → executeToolDirect() via ToolRegistry│
│     d. Record result as observation                      │
│     e. Repeat until "done", a stop, a local error, or    │
│        3 turns in a row that run nothing                 │
│                                                          │
│  3. Return consolidated results to AgentLoop             │
│     (which feeds them back to cloud LLM as observation)  │
│                                                          │
│  Constraints:                                            │
│  • skill_create is BLOCKED (only cloud can create skills)│
│  • Partial results returned on timeout/error             │
│  • All tool execution goes through same ToolRegistry     │
└──────────────────────────────────────────────────────────┘
```

### 4.5 LLM Provider Routing

`LlmRouter.java` implements a simple routing policy:

```
selectProvider(task):
  if local-only is on, or the task has gone local:
    return localProvider          ← the owner's switch, or the cloud could not be reached
  if cloudProvider is configured:
    return cloudProvider          ← the main loop, codegen, the library analysis
  else:
    return localProvider          ← degraded mode
```

The old architecture had complex routing logic (confidence thresholds, circuit breakers, blocked-tool escalation, thinking-failure tracking). All of that has been removed. Every model call of a task chooses through `selectProvider`. A cloud call that cannot reach its model (`LlmException.unreachable`: a failed connection, 401/402/403, no credit, a retryable failure the backoff gave up on) is asked again once if it was a first broken connection; otherwise the task goes local for the rest of its steps and the chat says why (`AgentLoop.goesOnWithoutTheCloud`). The next task tries the cloud again.

### 4.6 Prompt Caching (Anthropic)

When using Anthropic as the cloud provider, the system supports **prompt caching** to reduce costs:

- The system prompt is split into two parts by a `CACHE_BOUNDARY_MARKER`
- **Before the marker**: Static content (system identity, tool descriptions, rules) — cached across requests
- **After the marker**: Dynamic content (teaching log, user preferences, conversation context) — not cached
- Anthropic's cache breakpoints are set on the static portion, so repeated calls within the cache TTL (~5 minutes) pay reduced input token costs

### 4.7 Graceful Degradation

Degraded means: the task runs local only (Free in time vs cost: the owner's default, on the settings page or by `/local on`, or its chat's own choice next to the message box), no cloud is configured, or the task's cloud model could not be reached (§4.5).

| Capability | Cloud Available | Degraded (local LLM runs the task) |
|-----------|----------------|------------------------------|
| Main agent loop | Cloud LLM orchestrates | Local LLM orchestrates (reduced quality, told why in its prompt) |
| Tool execution | All tools available | All tools available, offered to it directly |
| Delegation | Cloud delegates to local | Only to read private results, which stay descriptors as on the cloud |
| Skill creation | Available | Available (local LLM generates, lower quality) |
| Conversational chat | Cloud quality | Local quality |

### 4.8 Teaching & Skill Improvement

The teaching system remains conceptually similar to v0.2, but is now driven by the cloud LLM's decisions in the main loop rather than a separate Mentor/Executor feedback pipeline:

1. **Teaching log**: Bounded append-only log (max 30 entries), injected into the cloud LLM's system prompt after `CACHE_BOUNDARY_MARKER`
2. **Skill repair**: When a skill fails, the cloud LLM in the main loop decides whether to retry, repair, or create a new skill — no separate "Mentor review" step
3. **Distillation**: Periodic compression of teaching log entries to prevent prompt bloat
4. **Skills absorb knowledge**: Teaching notes are turned into code changes in skill scripts wherever possible, removing them from the prompt

---

## 5. Skill System

### 5.1 Skill Structure

```
skills/
├── manifest.json                 # Lightweight index (always loadable)
├── core/                         # Built-in skills (ship with OwnClaw)
│   ├── send_email/
│   │   ├── SKILL.yaml            # Metadata
│   │   ├── skill.py              # Implementation
│   │   └── requirements.txt      # Python deps
│   ├── browse_web/
│   ├── file_operations/
│   ├── shell_command/
│   ├── text_summarize/
│   ├── http_request/
│   └── schedule_task/
├── generated/                    # Mentor-created skills (system-wide)
│   └── {skill_name}/
│       ├── v1/                   # Versioned directories
│       ├── v2/
│       └── current -> v2         # Symlink to active version
└── users/                        # Per-user custom skills
    └── {user_id}/
        └── {skill_name}/
```

### 5.2 SKILL.yaml Format

```yaml
name: send_email
version: 2
description: "Send an email via SMTP with auto-detection of SSL/STARTTLS"
summary: "Sends email with subject and body to a recipient via SMTP"  # For manifest

# When should this skill be selected
triggers:
  keywords: [email, mail, send, message, notify]
  intents: [send_communication, notify_person]

# What the skill needs
parameters:
  - name: to
    type: string
    required: true
    description: "Recipient email address"
  - name: subject
    type: string
    required: true
  - name: body
    type: string
    required: true
  - name: attachments
    type: list
    required: false

# What credentials are needed (injected as env vars)
credentials:
  - SMTP_HOST
  - SMTP_PORT
  - SMTP_USER
  - SMTP_PASS

# Sandbox permissions
permissions:
  network: true          # Needs outbound network
  filesystem: read-only  # No fs writes needed
  timeout: 30            # Max execution seconds

# Skill metadata
complexity: low          # low | medium | high
created_by: system       # system | mentor | user
tested: true
reversible: false        # Can this action be undone?

# Version history
changelog:
  - version: 2
    date: "2026-02-20"
    change: "Auto-detect SSL vs STARTTLS based on port"
  - version: 1
    date: "2026-02-15"
    change: "Initial version"
```

### 5.3 manifest.json (Lightweight Index)

This file is what the Executor scans to preselect skills. It must stay small.

```json
{
  "skills": [
    {
      "name": "send_email",
      "version": 2,
      "summary": "Send email via SMTP with auto SSL detection",
      "keywords": ["email", "mail", "send", "notify"],
      "complexity": "low",
      "params": ["to", "subject", "body", "attachments?"],
      "credentials": ["SMTP_*"],
      "reversible": false
    },
    {
      "name": "browse_web",
      "version": 1,
      "summary": "Fetch and extract content from a URL",
      "keywords": ["browse", "web", "url", "fetch", "scrape"],
      "complexity": "medium",
      "params": ["url", "selector?", "wait_for?"],
      "credentials": [],
      "reversible": true
    }
  ]
}
```

**Size**: ~150-250 bytes per skill. Even with 200 skills, the manifest is ~50KB — easily fits in local LLM context. No need to send to Mentor.

### 5.4 Skill Matching

Skill matching is the most frequently-executed Executor operation. It must be efficient.

#### LLM-Based Matching

The Executor receives the user's task + manifest.json and uses a **structured prompt** to select skills:

```
Given this task and available skills, select the most relevant skills.

TASK: "{user_message}"

AVAILABLE SKILLS:
{manifest_json_content}

Respond with JSON: {"matches": [{"name": str, "confidence": 0.0-1.0, "reason": str}], "overall_confidence": 0.0-1.0}
```

This is a single local LLM call. The manifest is small enough to include in full for <100 skills. For larger manifests, a pre-filter by keyword overlap narrows to ~20 candidates before sending to the LLM.

#### Plan Cache (Skip Matching Entirely)

For **recurring tasks** (crons, repeated actions), the system maintains a plan cache:

```json
{
  "cache_key": "hash(normalized_task_description)",
  "plan": { ... },
  "hit_count": 47,
  "last_used": "2026-02-22T10:00:00Z",
  "skill_versions_at_creation": {"send_email": 2, "file_read": 1}
}
```

Cache invalidation triggers:
- A skill used in the cached plan is updated to a new version
- Plan has failed 2+ times since caching
- User explicitly requests re-planning (`/replan`)
- Cache entry age exceeds configurable TTL (default: 30 days)

When a cache hit occurs: **zero Ollama inference, zero cloud tokens**. SkillRunner just executes the cached plan directly.

### 5.5 Skill Lifecycle

```
                    ┌──────────────────┐
                    │   Task arrives    │
                    └────────┬─────────┘
                             ▼
                    ┌──────────────────┐
                    │ Check plan cache  │
                    └────────┬─────────┘
                        ┌────┴────┐
                        │         │
                   Cache hit  Cache miss
                        │         │
                        │         ▼
                        │  ┌──────────────────┐
                        │  │ Executor: LLM     │
                        │  │ skill matching    │
                        │  └────────┬─────────┘
                        │           ▼
                        │  ┌────────┴────────────┐
                        │  │                     │
                        │  Skills found    No skills match
                        │  │                     │
                        │  ▼                     ▼
                        │  Mentor plans    Mentor creates:
                        │  (normal flow)   • SKILL.yaml
                        │  │               • skill.py v1
                        │  │                     │
                        │  │                     ▼
                        │  │              SkillRunner tests
                        │  │              in sandbox (dry run)
                        │  │                     │
                        │  │                ┌────┴────┐
                        │  │                │         │
                        │  │              Pass      Fail
                        │  │                │         │
                        │  │                ▼         ▼
                        │  │           Add to      Mentor refines
                        │  │           manifest    (feedback loop)
                        │  │                │
                        │  └────────┬───────┘
                        │           ▼
                        └──→ Execute plan
                                    │
                                    ▼
                            Cache plan for
                            future reuse
```

### 5.6 Skill Versioning

Skills are versioned to allow safe updates without breaking cached plans.

```
skills/generated/weather_check/
├── v1/
│   ├── SKILL.yaml
│   ├── skill.py
│   └── requirements.txt
├── v2/
│   ├── SKILL.yaml       # Updated by Mentor
│   ├── skill.py          # Updated by Mentor
│   └── requirements.txt
└── current -> v2          # Symlink/pointer to active version
```

**Version lifecycle**:
1. Mentor generates v1 → tested → activated → added to manifest.
2. Teaching note triggers skill update → Mentor generates v2 → tested → activated.
3. `manifest.json` records current version number.
4. Plan cache entries record which skill versions they were built with. If version changes, cache is invalidated for plans using that skill.
5. Old versions are retained (configurable retention, default: keep last 3 versions) for rollback.
6. If v2 fails repeatedly, automatic rollback to v1 + alert to user.

**Manifest auto-rebuild**: The manifest is regenerated whenever a skill is added, updated, or removed. The skill engine watches the skills directories for changes.

### 5.7 Skill Generalization

When Mentor notices similar skills being created, it can:
1. Merge them into a more general skill
2. Create a skill "family" with shared base logic
3. Parameterize differences

Example: "send_slack_message" + "send_discord_message" → generalized "send_chat_message" with a `platform` parameter.

The Executor can propose generalization: "I have 3 skills that all send messages to different platforms. Should I ask Mentor to unify them?"

### 5.8 Skill Output and Progress

A skill cannot ask the user anything while it runs. The agent asks between steps (`ask_user`),
and the owner's answer starts the next task, which reads the chat it came from (§7.1).

```
Java → [JSON params via stdin] → skill.py → [JSON result via stdout] → Java
```

A skill's input is read to the end before skill.py is loaded, so no answer could ever reach it: a skill whose result is a `{"type": "need_input", ...}` dict fails, saying need_input is not supported -- on the host and in a container alike (`DynamicSkill`, where the result is parsed). A result that merely has a key or a value named need_input is an ordinary result. A skill that needs something from the user should fail saying what it needs; the agent can ask, and run it again with the answer as a parameter.

**Progress reporting** (any skill):
```python
def run(params):
    report_progress('Downloading...', percent=45)
    ...
    report_progress('Downloading...', percent=90)
    ...
    return {'success': True, 'output': summary}
```

Each `report_progress` call prints a `{"type": "progress", ...}` line to the runner's stdout; the sandbox forwards it to the user's chat when the run has somewhere to send it, and never counts it as output. The result is the dict `run()` returns, which the runner prints last, on a line of its own; that line is what is parsed. A result whose top-level `"type"` is `"progress"` is taken for a progress line, so the skill contract the model writes to reserves the `type` key.

### 5.9 Skill Dependency Management

Python dependencies are managed per skill group to balance isolation vs disk usage:

```
skills/
├── _envs/                        # Shared virtual environments
│   ├── base/                     # Common deps (requests, beautifulsoup4, etc.)
│   └── {skill_group}/            # Group-specific deps
├── core/
│   └── browse_web/
│       └── requirements.txt      # "requests>=2.31" → resolved in base env
└── generated/
    └── complex_scraper/
        └── requirements.txt      # "playwright>=1.40" → gets own env
```

**Rules**:
- Skills with only common dependencies use the shared `base` env.
- Skills with unique/heavy dependencies get their own venv (created on first use).
- `requirements.txt` specifies pinned versions. SkillRunner resolves which env to use.
- Env rebuild is triggered when requirements change (tracked by hash).

### 5.10 Skill Validation

Every skill — core, Mentor-generated, or user-provided — must pass validation before activation. `SkillValidator.java` enforces:

#### Static Checks (no execution)

1. **SKILL.yaml schema compliance**: All required fields present, correct types, version is integer
2. **Entry point exists**: `skill.py` file present and non-empty
3. **Function signature**: `skill.py` must be directly executable (`if __name__ == "__main__"` block)
4. **Stdout protocol**: Static scan for at least one `json.dumps({"type": "result", ...})` output path
5. **Banned imports**: Flag `os.system`, `subprocess.Popen` without sandboxed flag, `ctypes`, `socket` when `network: false` in SKILL.yaml
6. **Requirements parseable**: `requirements.txt` (if present) is pip-parseable, no git/URL sources (security risk)
7. **Size limits**: `skill.py` < 50KB, `requirements.txt` < 10 entries

#### Sandbox Dry Run

1. Inject test parameters (from `test_params` in skill creation request, or auto-generated stubs)
2. Execute in sandbox with **network disabled** and short timeout (10 seconds)
3. **Pass criteria**:
   - Exit code 0
   - stdout contains at least one valid JSON line with `"type": "result"`
   - stderr does not contain `Traceback` (Python exception indicator)
   - Execution completes within timeout
4. **On failure**: Skill is rejected with detailed error. If Mentor-generated, the error is fed back to Mentor for a retry (up to 2 attempts).

#### Post-Activation Monitoring

- First 3 real executions of a new skill are flagged in the event log as `skill.probationary`
- If 2+ of the first 3 executions fail: skill is auto-deactivated, previous version restored (if exists), user notified
- Monitoring resets when a skill is updated to a new version

---

## 6. Multi-User Model

### 6.1 User Profile

```
users/{user_id}/
├── profile.json          # Name, preferences, timezone, language
├── credentials.enc       # Encrypted credential vault
├── preferences.json      # Learned preferences (maintained by Executor)
├── credential_grants.json# Skill→credential approval records
├── skills/               # User-specific skills
│   └── {skill_name}/
├── conversations/        # Compressed conversation history
│   └── {session_id}.db
└── settings.json         # LLM preferences, UI prefs
```

### 6.2 Profile Schema

```json
{
  "user_id": "uuid",
  "display_name": "John",
  "telegram_id": 123456789,
  "timezone": "Europe/Prague",
  "language": "en",
  "mentor": {
    "provider": "anthropic",
    "model": "claude-sonnet-4-20250514"
  },
  "executor": {
    "model": "qwen2.5:14b",
    "temperature": 0.3
  },
  "sandbox": {
    "network_default": "deny",
    "max_execution_time": 60
  }
}
```

### 6.3 User Preferences (Local, Not Mentor)

User preferences are tracked **entirely by the Executor** (local LLM). The Mentor never sees or manages preferences — this avoids prompt bloat on cloud calls.

The Executor maintains a `preferences.json` per user:

```json
{
  "communication": {
    "preferred_email_style": "bullet points, concise",
    "default_recipients": {"notes": "john@example.com", "reports": "team@example.com"}
  },
  "behavior": {
    "confirmation_before_send": true,
    "verbose_progress": false,
    "default_summary_length": "short"
  },
  "learned_patterns": [
    {"pattern": "Every Monday 9am: summarize weekend emails", "confidence": 0.9, "occurrences": 12},
    {"pattern": "Meeting notes always go to john@", "confidence": 0.8, "occurrences": 5}
  ],
  "last_distilled": "2026-02-20T10:00:00Z"
}
```

**How preferences accumulate**:
1. Executor observes user corrections ("No, send bullets not paragraphs") and logs the preference.
2. After N interactions (configurable), Executor **self-distills**: reviews accumulated observations and produces a clean, non-redundant preferences.json using its own LLM inference.
3. Preferences are injected into Executor's prompt as a compact header (~100-200 tokens).
4. Preferences are **never** sent to Mentor. Mentor operates on task structure only.

### 6.4 Authentication

- **WebUI**: Login via username/password. Session token via JWT (30 days), good for as long as the account has the password it was issued with. Every account changes its own password in Settings → Accounts (`POST /api/auth/password`): every other login ends, and the account's open sockets are closed.
- **Owner**: The first account created is the owner (`ownclaw.auth.owner` overrides this by username). Self-registration exists only for that first account; afterwards `POST /api/auth/register` requires the owner's token. Every account can run code on the host, so accounts are never open to the public.
- **Managing accounts** (owner only; Settings → Accounts in the web UI, `/api/users`, or chat commands): `/user list`, `/user add <username> <password>`, `/user disable <username|id>` (blocks login, invalidates existing tokens, unlinks Telegram; data is kept), `/user telegram <username> <telegram id>`.
- **Telegram**: Only Telegram IDs the owner has linked may use the bot. An unknown sender is told their ID and ignored; no account is created for them. A forwarded message goes on with a line in front that says who wrote it: it is never a command and never a source of facts. A reply brings the message it replies to, as the chat has it (`telegram_messages`), in its cloud-safe text. Files are not read: the sender is told so.
- There are no other roles yet: apart from account management, every account has the same powers.

### 6.5 User Isolation

| Resource | Isolation Level |
|----------|----------------|
| Conversations | Fully isolated per user |
| Credentials | Encrypted per user, separate keys |
| Credential grants | Per user — approval decisions are personal |
| Skills | Core shared + per-user custom |
| Preferences | Fully isolated, maintained by Executor locally |
| Sandbox | Separate sandbox per execution |
| Token usage | Tracked per user |

---

## 7. Conversation Management

### 7.1 Context: The Whole Chat

A task started from a chat reads that chat — the one its own message was saved in, not whichever
is open now — oldest first and every message whole: each question asked before it, each answer so
far, and under the answer of each earlier task that finished, the record of what it did. Only the
conversation: status lines, command replies and wizard prompts are not part of it. A handle in an
earlier message is written in words, because the task numbers its own results from 1. A private
answer is read as the note that it exists, never its text, and a file as a description, never its
name or its bytes. Nothing is summarised or dropped to fit a window. A request longer than the
model's context window folds the task's largest results and the chat's longest messages, then the
chat's oldest messages to a line each, and the step is asked again (§7.3); a request still too long
once nothing is left to fold ends the task with the provider's plain message that it is. Scheduled
and `/bg` runs read no chat.

### 7.2 Conversation Storage

SQLite table per user:

```sql
CREATE TABLE conversations (
    id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL,
    session_id TEXT NOT NULL,
    role TEXT NOT NULL,          -- user | executor | mentor | system | status
    content TEXT NOT NULL,
    tokens_used INTEGER,
    timestamp DATETIME DEFAULT CURRENT_TIMESTAMP,
    metadata JSON               -- skill used, plan reference, etc.
);

CREATE TABLE session_summaries (
    session_id TEXT PRIMARY KEY,
    user_id TEXT NOT NULL,
    summary TEXT NOT NULL,       -- Rolling compressed summary
    last_updated DATETIME,
    total_messages INTEGER,
    total_tokens_cloud INTEGER,
    total_tokens_local INTEGER
);
```

The summariser is gone (§7.1), and migration 027 dropped what it left on `conversations`: the
`compressed` mark on the rows it had summarised, and `compressed_content`, which nothing ever
wrote. `session_summaries` is empty, and nothing reads or writes it; the table stays for one more
release, because the release before 027 still deletes a chat's summary with the chat.

### 7.3 Nothing Is Compressed

Prompts carry every message and every result whole — a private result as its descriptor — and
code-written endings and records, not summaries. Nothing is cut beforehand. When a prompt does not
fit the model's context window, the provider says so, and the largest results are folded: each is
shown as its first 2,000 characters and a note of its size, and `read_result` reads any part of it,
or finds a text in it. What the task's steps are shown and read of a folded result is cut from it
with its secrets removed, never through a secret, an identifier or one of the owner's named values,
so no piece of one reaches the gateway in a form it no longer recognises. A delegation's
conversation with the local model folds the same way, its results and its reads of them; its
`read_result` names its results by number and reads them as they are, since nothing of that
conversation goes to the cloud. The chat a
task reads folds too: a message of it longer than 4,000 characters by size, among the results, and
then, while the prompt still does not fit, its messages from the oldest, each to one line -- its
number, its size and how it began -- but for the newest two; `read_result` with `message` reads one
whole. A folded result or message stays folded, and the step is asked again. The task ends saying
the prompt is too long only once nothing is left to fold: the task's message, what the model wrote,
the tools offered, and the results the cloud hands a delegation in its instructions, are never
folded. A reply that filled the window from a request well inside it folds nothing.

---

## 8. Security Model

### 8.1 Sandbox Architecture

Every Python process OwnClaw starts on the host for skills -- a skill's run, its syntax and load checks, venv and pip -- goes through `SkillJail`, which wraps it in an unprivileged bubblewrap jail. A jailed process sees the host read-only, with a tmpfs over every directory the service keeps state in (database, `.env`, uploads, other skills, logs, backups), over journald's store and the crash dumps (`/var/crash`, `/var/lib/apport/coredump`, `/var/lib/systemd/coredump`), and over all of `/run` but the resolver's directory (docker's socket, the system bus, the users' runtime directories); the skill's own directory is writable, its authored files and the files the task was handed are read-only, `/tmp` (the same directory at `/var/tmp`) is its account's -- shared by that account's skills and kept between their runs and across restarts, walked for a hard link out the first time each start binds it (the entry holding one is set aside, and so is an entry that cannot be checked whole), and what no run of the account has read or written for a week removed, hourly -- sooner, the largest first, while its disk has less than 1 GiB free; readable by the service user alone, and reset to that before each run; the checks and venv/pip get a fresh one each time -- `/dev/shm` and `/dev/mqueue` are its own, the PID namespace is new and the network is the host's. So a skill sees the host's files but only its own processes, and systemd's and the host daemons' sockets are gone, except systemd-resolved's own varlink sockets in the resolver's directory: name lookups answer there, and its privileged methods refuse. systemctl, timedatectl, hostnamectl, loginctl, busctl, resolvectl, nmcli and the docker CLI fail inside it, journalctl exits 0 with no entries, logger exits 0 while nothing is logged, and Python's `SysLogHandler` prints a logging-error traceback to stderr for each record. The network being the host's, everything listening on loopback or on an abstract socket is reachable: CUPS, the service's own HTTP port (as for any client on the LAN), and on a dev host running as the owner, the owner's X11 display (whose `~/.Xauthority` a skill there can read) and a browser's debug port. The kernel session keyring is the JVM's (bubblewrap has no option for a new one): a skill sees its keys and can add its own, which outlive the run. While the jail is working, a launch it cannot isolate (a tampered skill directory, a hard link out, a bind reaching protected state) is refused, never run unjailed. The mode comes from the root-owned `.env` (`OWNCLAW_SANDBOX_ISOLATION`): `auto` (default) jails once `bwrap-path` (default `/usr/bin/bwrap`) passes its self-check -- in a process where no skill has run unjailed yet, so after installing bubblewrap, restart OwnClaw (the root update timer installs bubblewrap, makes that restart and logs the state the jail started in: deploy/README.md, Required packages); while bwrap is absent or cannot start a jail at all -- a bwrap that cannot mount the jail's own `/dev/mqueue` cannot start one -- it runs skills unjailed with a warning; a self-check that cannot run at all while bwrap is there (no disk space, a timeout) refuses every launch and looks again each minute; a self-check that runs and fails an item, or a jail that has worked in this process and stops starting, refuses every launch; `required` refuses every launch while the jail is not working; `off` is for development and Windows. Each jailed run holds one user namespace while it runs, so `user.max_user_namespaces` (per Linux user) caps how many run at once; the start warns when it is below 16. A self-check that bubblewrap fails for want of a free namespace refuses and looks again: runs already going can hold them all, so it never takes that for a host that cannot jail (a limit of 0 still is one). `expose` lists host paths a jailed skill may still read, the browser builds under `~/.cache/ms-playwright` among them unasked; entries that overlap what the jail hides, or hold a hard link to a file outside them, are dropped. A skill with `system_packages` runs in docker/podman instead when one is available (`ContainerSandbox`) -- refused while the jail refuses.

```
┌─────────────────────────────────────────────┐
│              OwnClaw Process (Java)          │
│                                              │
│  ┌────────────────────────────────────────┐  │
│  │          SkillJail (bubblewrap)         │  │
│  │                                         │  │
│  │  Linux: every host Python of a skill    │  │
│  │  • Host read-only; service state, the   │  │
│  │    journal and /run under tmpfs         │  │
│  │  • Skill dir writable; authored files,  │  │
│  │    env, handed files read-only          │  │
│  │  • The account's /tmp, own PID namespace│  │
│  │  • Network: the host's                  │  │
│  │  • Killed after N s without output      │  │
│  │                                         │  │
│  │  system_packages: docker                │  │
│  │  Windows (dev): unjailed (mode off)     │  │
│  └────────────────────────────────────────┘  │
│                                              │
│  Credential Injection:                       │
│  • Credentials decrypted in Java memory      │
│  • Passed on stdin with the input; the       │
│    runner puts them in the skill's own env   │
│  • Never in bwrap's or the runtime CLI's env │
│  • Never written to disk unencrypted         │
│  • Only credentials its user granted the     │
│    skill; all it declares, or none (§8.3)    │
│                                              │
│  I/O Protocol:                               │
│  • Java writes JSON params to skill's stdin  │
│  • Skill writes JSON lines to stdout:        │
│    - {"type":"progress","message":"..."}     │
│    - need_input: fails the run (§5.8)        │
│  • Stderr captured for debugging             │
│  • Exit code: 0 = success, non-zero = error  │
└─────────────────────────────────────────────┘
```

### 8.2 Credential Vault

- **Encryption**: AES-256-GCM, per-user encryption key
- **Key derivation**: PBKDF2-HMAC-SHA256 (100,000 iterations) from a system master key and a per-user salt. The master key is generated at first start and kept in the database (`system_settings`), so the database is what must stay out of a skill's reach: the jail hides it (§8.1), and the ops API refuses to query `system_settings` and `credential_vault`. It is out of other accounts' reach on the host too: the service starts with umask 077, and at every start the database, its WAL and shared-memory files and the directory they are in lose any permission of the group and of others (`DatabaseInitializer`); `/api/ops/health` shows the database file's mode.
- **Storage**: Encrypted blob in SQLite
- **Access**: Skills declare required credentials in SKILL.yaml; a skill is handed a credential only when the user it runs for granted that skill that credential (§8.3), and it is handed all it declares or none
- **Audit**: Each run that is given credentials is logged: the skill, the user and the key names, never a value

### 8.3 Credential Grants

A skill is code the agent wrote, and declaring a credential in SKILL.yaml is not being allowed to read it. The vault hands a skill a credential only when the user the run is for **granted that skill that credential**. One it was not granted is not read from the vault for it, and with one refused the skill is handed nothing and is not started: a skill does not run on half of what it declares.

**Where it is decided.** `CredentialVault.forSkill` is the one place a skill's credentials are read, and it asks `CredentialGrantService` (table `credential_grants`: user, skill name, credential name). Whoever calls a skill asks first (`Tool.ungranted`: the cloud model's own call in `AgentLoop`, a delegated call in `LocalExecutor`), so a refused call runs nothing and records no result, and is not taken for a failure of the skill to repair.

**Who grants.** Only the user, in a command they send in a chat. No tool or action a model can call makes a grant, and the answers a model offers to click never hold a command.

| Command | What it does |
|---------|--------------|
| `/grant <skill> [KEY ...]` | Lets the skill read the credentials named, or every one it declares. Only what the skill declares can be granted |
| `/revoke <skill> [KEY ...]` | Takes that back: the ones named, or all of them |
| `/grants` | What each skill may read, and which skills wait for a grant |

**How the user is asked.** A task that could not run a skill says so at its end, in a line OwnClaw writes itself, and offers the granting command to click:

```
🔑 send_report was not run: you have not allowed it to read SMTP_HOST, SMTP_PASSWORD
   from your vault. To allow it, send: /grant send_report SMTP_HOST SMTP_PASSWORD
```

**What a grant covers.** A skill's name and a credential's name, for one user. A skill the owner's tasks write again under its name — a repair, a change the owner asked for — keeps what it was granted, as it must for a repair to leave it working: there a grant is trust in the skill as the owner's agent keeps it, not in one version of its code. Written again by any other account, it keeps that account's grant only (below). A credential a skill declares later is not granted with the rest, and until its user grants it the skill is not run.

**When a grant ends.** With `/revoke`; when the skill is deleted; and when a skill is made under a name no skill holds any more, so a new skill starts with no grant whatever one of that name was granted before. When an account other than the owner writes a skill again, every other account's grant for it ends: its author could otherwise put any code under the owner's grant. They end before the new code is written, so a write that fails half way leaves the old code without those grants, never new code with them; when they cannot be ended, nothing is written; and `/grant` is refused while a skill is being written, so none is made for code that is about to be replaced. A directory brought back from quarantine through the operations API is treated as a rewrite by its author: one the owner's tasks wrote, or with no author, keeps the grants of its name, and one another account wrote keeps that account's alone. Deleting a credential ends nothing: a credential stored later under that name is read by what was granted the name.

**Skills that existed before grants were checked.** They keep the credentials they were being handed: at the first start of that release each registered skill was granted, once, the credentials it declares, for every user whose vault held them -- a skill another account than the owner wrote, for that account only. A skill made since is granted by its user or not at all.

**Never handed to any skill**: `GUARDIAN_LINK_SECRET`, which signs the links that open the chat as verified (§8.2).

### 8.4 Threat Model

| Threat | Mitigation |
|--------|-----------|
| Malicious skill code | SkillJail (bubblewrap), once bubblewrap is installed: the host read-only, the service's state hidden, only its own directory and its account's /tmp writable (§8.1); until then the systemd unit's limits |
| Credential exfiltration | A skill reads only the credentials its user granted it (§8.3); with the jail on, the database and .env are hidden from it (§8.1). A skill that was granted a credential can send it anywhere its code chooses: the network is shared, not filtered |
| Unauthorized credential access | A credential a skill was not granted is never handed to it, and the skill is not run (§8.3) |
| Mentor generating credential-grabbing skills | A new skill reads no credential until its user grants it, in a command only they can send (§8.3). Not covered: a skill that already holds a grant, rewritten under its own name by the owner's own agent, keeps it (another account's rewrite ends everyone else's grant). What runs is the code a grant was given for: the runner imports nothing from the skill's directory but skill.py, so a module a run leaves there is never code to the next; the environment is read-only to a run and gains a package only from the skill's requirements, or from a self-heal of a module skill.py itself imports, named by the runner and never by what a run printed. A file a run leaves is still data the next run's code may read, and the directory is shared by every account that runs the skill |
| Prompt injection via user input | Executor uses structured I/O, not raw string interpolation |
| Mentor generating harmful skills | A new skill is checked for its syntax and that it imports and defines run(), inside the jail; what it does is not judged. The critic blocks duplicates of existing skills |
| Multi-user data leakage | One SQLite database, rows keyed by account; each account's vault key is derived from one master key with its own salt; with the jail on, each account's skills see only its own /tmp and none of the database |
| Skill regression after update | Version rollback, old versions retained |

### 8.5 What the Cloud Model Is Sent

Every request to a cloud model goes through one door, `CloudGateway`, and every part of it --
system prompt, messages, the model's own replayed turns, tool descriptions and schemas -- through
one filter, `privacy.Redactor`:

- **Secrets are removed** and never come back: every vault value stored under a secret's name (as
  `«vault:KEY»`; one shorter than eight characters where it stands as a word), and what code
  recognises as a secret -- the value of a key or option named like a password, a key, a token or a
  secret (UCI, `uci show`, INI and env, JSON, YAML, query strings, command-line flags, `name=value`
  in a log line), the password in a URL, a WiFi QR code's key, a PEM private key, a password hash, a
  JWT, a token in a provider's published format (as `«secret removed»`). One rule says which names
  are a secret's, for the vault's keys and for what a skill prints. A tool call or a skill's code
  that holds a removed secret is refused before it runs: the marker is no value, and written to a
  router it would become the WiFi key.
- **Identifiers are replaced** by placeholders such as `<email_3>` or `<ssid_1>`: e-mail addresses,
  international phone numbers, IBANs, card numbers, MAC addresses, public IP addresses (private,
  loopback, link-local, CGNAT, documentation and multicast ranges stay as they are), SSIDs and
  client hostnames. The same value always gets the same placeholder for a user; the table is kept
  in `privacy_placeholders` and never sent; a value inside a quoted string is kept with its escapes
  undone. An SSID or hostname, once found under its name, is replaced wherever it stands as a word.
  Text that merely has a placeholder's shape goes as a placeholder of its own, so it comes back as
  itself.
- **Everything else goes as it is**: a router's configuration read with a password reaches the
  cloud whole but for its secrets and identifiers.

Every reply is put back before anything else reads it: placeholders the user's table knows become
the real values again, in the text and in every tool call's arguments, keys and values, so tools,
generated skill code, delegations, answers, stored chat rows and schedules all hold real values. A
placeholder that is a whole quoted string comes back between the other quotes when its value holds
the one, so code stays code. The gateway is the only code that writes or reads a placeholder. Each
call's ledger row counts the secrets removed and identifiers replaced, the task page shows them,
and the owner's chat says it after a step whose result the filter changed.

A result is **PRIVATE** -- the cloud is shown a description of it, never its text -- when it holds
personal content: a file the owner sent, the result of a skill whose credentials name a
personal-content source (`ownclaw.privacy.personal-sources`, by default `IMAP_` and `POP3_`: reading
mail), what references or repeats such a result, and, inside a delegation, whatever runs after the
local model has read one. Needing a credential alone does not make a result private. What the local
model writes after reading private data -- a delegation's answer -- is labelled by its content: it
stays private, as a handle the cloud can deliver without reading, only when it repeats a run of 32
characters, a whole short value, or a word shaped like a credential (letters and digits, eight or
more) of what it read; otherwise the cloud reads it, through the same filter. On a task holding a
file the owner is given the local model's answer either way. The canary (`PrivateIndex`) checks
the filtered request for runs of private results before it is sent.

The filter finds what has a shape or a name. A password in prose, a key with no label, or a
person's name in free text is not recognised.

---

## 9. Error Handling & Recovery

### 9.1 System-Level Failures

All system-level failures (as opposed to skill/task-level failures) are handled with retry, circuit breaking, and graceful degradation. Every failure is logged to the event log and, when user-impacting, surfaced as a chat status message.

| Failure | Detection | Recovery | User Message |
|---------|-----------|----------|-------------|
| Ollama unreachable | Health check ping (periodic) | Retry with backoff (3×: 5s/15s/30s). If still down: degrade to cached plans only, queue inference tasks. | "⚠️ Local AI temporarily unavailable. Cached tasks still work." |
| Ollama OOM / crash | Process exit or inference timeout | Restart attempt (if managed). Circuit breaker: 3 failures in 5min → stop retrying for 2min. | "⚠️ Local AI crashed. Attempting restart..." |
| Cloud API error (rate limit, 500, timeout) | HTTP status / timeout | Retry with exponential backoff. If persistent: try fallback provider (if configured). Queue Mentor tasks. | "⚠️ Cloud AI temporarily unavailable. Planning tasks queued." |
| Cloud API key invalid / quota exhausted | 401/403 response | No retry. Alert immediately. Block Mentor calls. | "❌ Cloud API key invalid or quota exhausted. Check settings." |
| SQLite locked (contention) | SQLITE_BUSY | Retry with short backoff (100ms × 3). WAL mode enabled on startup. | Transparent to user |
| SQLite corrupted | Integrity check on startup | Backup corrupt file, attempt `.recover`. If unrecoverable: fresh DB, log data loss. | "⚠️ Database issue detected. Some history may be lost." |
| Sandbox process crash | Non-zero exit + no result JSON | Treat as skill failure (step-level `on_fail` applies). Log stderr. | Normal skill failure flow |
| Sandbox timeout | Process killed after deadline | Same as crash. Log timeout duration. | "⏱️ Skill timed out after {timeout}s" |
| WebSocket disconnect mid-task | Connection close event | Task continues running. Pending approvals saved to DB. On reconnect: replay pending prompts + deliver results. | Results delivered on reconnect |
| Telegram API down | HTTP error | Messages go out in order on one sender thread. A 429 is waited out for as long as Telegram says; a 5xx or network failure is tried three times (after 1 s, then 2 s), and a part still not taken ends the message there. | The owner is told which part did not arrive; the web chat has the whole answer. Unreachable at the start, the bot keeps trying until Telegram answers; `/status` says how it stands |
| Disk full | IOException on write | Alert immediately. Stop accepting new tasks. In-memory tasks continue. | "❌ Disk full. Cannot save data." |

### 9.2 Circuit Breaker

> **Note (v0.3)**: The old per-LLM circuit breaker in LlmRouter has been removed. The cloud LLM always orchestrates; if it's unavailable, the system degrades to local-only mode. Circuit breaker logic may still be useful at the HTTP client level for retries.

For Ollama and cloud LLM connections:

```
CLOSED (normal) ──failure threshold──→ OPEN (blocking)
     ↑                                       │
     │                                  cooldown timer
     │                                       │
     └────── success ────── HALF-OPEN ──────┘
                          (try one request)
```

- **Failure threshold**: 3 failures in 5 minutes → open
- **Cooldown**: 2 minutes → half-open (try one request)
- **Success in half-open**: close circuit, resume normal
- **Failure in half-open**: reopen, wait another cooldown
- Separate circuit breakers for Ollama and each cloud provider

### 9.3 Graceful Degradation (Offline Mode)

When cloud LLM is unavailable:

| Capability | Normal | Degraded |
|-----------|--------|----------|
| Execute cached plans | ✅ | ✅ |
| Executor classify + match | ✅ | ✅ (local Ollama) |
| Mentor planning | ✅ | ❌ Queued |
| Skill generation | ✅ | ❌ Queued |
| Mentor review | ✅ | ⚠️ Skipped, marked unreviewed |
| Teaching / feedback | ✅ | ❌ Queued |
| Conversational chat | ✅ | ✅ (Executor local) |

Tasks requiring Mentor are queued with `pending_mentor` flag and processed when connectivity returns:
  "🔌 Cloud AI offline. This task requires planning — queued for when connectivity returns."

### 9.4 Partial Plan Recovery

If a multi-step plan is interrupted (system crash, restart):

1. **Task state persisted** after each step completes (written to `task_state` table in SQLite)
2. On restart, Task Orchestrator scans for interrupted tasks:
   - Completed steps → skip
   - Current step → re-execute (skills should be idempotent when possible)
   - Remaining steps → continue normally
3. User notified: "🔄 Recovered interrupted task: 'send report'. Resuming from step 3/5."
4. If task is too old (> 1 hour) or recovery fails → mark failed, notify user

### 9.5 Logging Strategy

All system-level events are logged to three destinations:

| Destination | Purpose | Audience |
|-------------|---------|----------|
| Event log (SQLite `events` table) | Structured audit trail, queryable via `/log` | User |
| Application log (SLF4J + Logback) | Ops/debugging, stack traces, system metrics | Developer/Admin |
| Chat status message | Real-time notification of critical issues | User |

Severity mapping: user-impacting failures → `ERROR`, transient retries → `WARN`, recovery actions → `INFO`.

---

## 10. Technology Stack

### 10.1 Core

| Component | Technology | Rationale |
|-----------|-----------|-----------|
| Core framework | Java 21 + Spring Boot | Mature, rich ecosystem, familiar |
| Build tool | Gradle (Kotlin DSL) | Standard for modern Java |
| HTTP/WS server | Spring WebFlux + WebSocket | Built into Spring Boot |
| Telegram integration | TelegramBots library | Most mature Java Telegram SDK |
| Database | SQLite (via sqlite-jdbc) | Embedded, zero-config |
| JSON handling | Jackson | Standard, fast |
| HTTP client (LLM APIs) | Spring WebClient or OkHttp | Async, streaming support |
| Encryption | javax.crypto (AES-256-GCM) | JDK built-in, no extra deps |
| Scheduling | Spring Scheduler | For periodic tasks, cleanup |
| Concurrency | java.util.concurrent (PriorityBlockingQueue, ExecutorService) | JDK built-in, well-tested |
| Schema migration | Liquibase | Industry standard, SQL + YAML changelogs, Spring Boot integration |

### 10.2 Skills Runtime

| Component | Technology | Rationale |
|-----------|-----------|-----------|
| Skill scripts | Python 3.11+ | Rich library ecosystem |
| Sandbox (Linux) | bubblewrap (bwrap), through SkillJail; docker for skills with system packages (rootless Podman cannot run under NoNewPrivileges) | Unprivileged, widely available |
| Sandbox (Windows) | A plain child process (isolation off) | Dev-mode: the environment allow-list only |
| Shared base env | Single venv with common libs (requests, beautifulsoup4, etc.) | Avoid re-installing common deps |
| Per-skill env | venv per skill (when skill declares custom deps) | Dependency isolation |

### 10.3 LLM Integration

| Component | Technology | Rationale |
|-----------|-----------|-----------|
| Cloud LLM (Orchestrator) | Direct API calls (Anthropic by default, or OpenAI) | Cloud always drives main agent loop; provider configurable via settings |
| Local LLM (Executor) | Ollama (qwen2.5:14b) | Executes delegated plans via LocalExecutor mini-loop |
| Unified interface | Internal adapter pattern (`LlmProvider`) | Java interfaces per provider (OpenAI, Anthropic, Ollama) |
| Provider routing | `LlmRouter` — always cloud, local fallback | Simplified from old confidence-based routing |
| Prompt caching | Anthropic `CACHE_BOUNDARY_MARKER` | Static prompt content cached to reduce costs |
| Ollama concurrency | None in the application: the Ollama server decides how many requests run at once | 7-14B models need most of the GPU |

### 10.4 Frontend (WebUI)

| Component | Technology | Rationale |
|-----------|-----------|-----------|
| Framework | React or plain HTML+JS (TBD) | WebSocket chat UI |
| Communication | WebSocket | Real-time streaming response |
| Auth | JWT tokens | Standard, stateless |
| Event stream | WebSocket channel for status/progress messages | Chat-centric UX |

---

## 11. Project Structure

```
ownclaw/
├── build.gradle.kts
├── settings.gradle.kts
├── src/
│   └── main/
│       ├── java/com/ownclaw/
│       │   ├── OwnClawApplication.java          # Spring Boot entry point
│       │   │
│       │   ├── core/
│       │   │   ├── TaskOrchestrator.java         # Main task flow coordinator
│       │   │   ├── TaskQueue.java                # Priority queue + task state machine
│       │   │   ├── TaskPlan.java                 # DAG plan data model (steps, deps, conditions)
│       │   │   ├── TaskStep.java                 # Single step in a plan (skill, params, on_fail)
│       │   │   ├── FeedbackLoopManager.java      # Manages Mentor↔Executor rounds
│       │   │   ├── TokenUsageTracker.java        # Per-user token accounting
│       │   │   ├── PlanCache.java                # LRU cache for recurring task plans
│       │   │   ├── EventLog.java                 # Structured event log, streams to user chat
│       │   │   ├── ConditionEvaluator.java       # Evaluates plan step conditions (Java parser)
│       │   │   └── CircuitBreaker.java           # Circuit breaker for Ollama + cloud providers
│       │   │
│       │   ├── mentor/
│       │   │   ├── MentorService.java            # Plans, reviews, teaches
│       │   │   ├── MentorPromptBuilder.java      # Builds compressed prompts + system prompt
│       │   │   ├── SkillGenerator.java           # Creates new skills via Mentor
│       │   │   └── TeachingPipeline.java         # Handles teaching entries, distillation
│       │   │
│       │   ├── executor/
│       │   │   ├── ExecutorService.java           # Local LLM interaction (classify, compress)
│       │   │   ├── SkillMatcher.java              # LLM-based skill matching + cache lookup
│       │   │   ├── TaskPreprocessor.java          # Compression, context preparation
│       │   │   ├── ResultCompressor.java          # Compresses outputs for Mentor
│       │   │   └── PreferencesManager.java        # Manages per-user preferences (local LLM)
│       │   │
│       │   ├── skillrunner/
│       │   │   ├── SkillRunnerService.java        # Executes skills in sandbox
│       │   │   ├── SkillInteractionHandler.java   # Waits for the answer to a setup-wizard question
│       │   │   ├── SkillRollbackHandler.java      # Handles versioned rollback on failure
│       │   │   └── SkillOutputParser.java         # Parses JSON-lines from skill stdout
│       │   │
│       │   ├── llm/
│       │   │   ├── LlmProvider.java               # Interface
│       │   │   ├── OllamaProvider.java            # Local (Executor + SkillRunner)
│       │   │   ├── AnthropicProvider.java          # Cloud (Mentor)
│       │   │   ├── OpenAiProvider.java             # Cloud (Mentor)
│       │   │   ├── DeepSeekProvider.java           # Cloud (Mentor)
│       │   │   ├── MistralProvider.java            # Cloud (Mentor)
│       │   │   ├── LlmMessage.java                # Unified message model
│       │   │   └── LlmResponse.java               # Unified response model
│       │   │
│       │   ├── skills/
│       │   │   ├── SkillManifest.java             # Loads/queries manifest.json
│       │   │   ├── SkillLoader.java               # Resolves skill directory → script
│       │   │   ├── SkillValidator.java            # Validates generated skills
│       │   │   ├── SkillVersionManager.java       # Manages numbered versions + symlinks
│       │   │   ├── SkillDependencyResolver.java   # Manages shared/per-skill Python envs
│       │   │   └── SkillModel.java                # SKILL.yaml data model
│       │   │
│       │   ├── sandbox/
│       │   │   ├── SandboxManager.java            # Interface
│       │   │   ├── SkillJail.java                 # bubblewrap jail around every host Python of a skill
│       │   │   ├── ProcessSandbox.java            # Runs a skill's Python, through SkillJail
│       │   │   ├── ContainerSandbox.java          # docker, for skills with system packages
│       │   │   └── SandboxResult.java             # Execution result model
│       │   │
│       │   ├── users/
│       │   │   ├── UserProfile.java               # User data model
│       │   │   ├── UserRepository.java            # SQLite persistence
│       │   │   ├── CredentialVault.java           # Encrypted credential store
│       │   │   └── CredentialGrantService.java    # Which skill may read which credential (asked by the vault)
│       │   │
│       │   ├── conversation/
│       │   │   ├── ConversationService.java       # Manages chat sessions
│       │   │   ├── ConversationRepository.java    # SQLite persistence
│       │   │   ├── ContextWindowManager.java      # Active context management
│       │   │   └── SessionSummary.java            # Rolling summary model
│       │   │
│       │   ├── observability/
│       │   │   ├── EventLogService.java           # Writes + queries structured events
│       │   │   ├── ChatStatusEmitter.java         # Streams status messages to user chat
│       │   │   └── EventRepository.java           # SQLite persistence for events
│       │   │
│       │   ├── interfaces/
│       │   │   ├── telegram/
│       │   │   │   ├── TelegramBotService.java    # Bot lifecycle
│       │   │   │   ├── TelegramMessageHandler.java# Message routing
│       │   │   │   └── TelegramUserResolver.java  # Telegram ID → OwnClaw user
│       │   │   │
│       │   │   └── web/
│       │   │       ├── WebController.java         # HTTP endpoints
│       │   │       ├── WebSocketHandler.java      # Chat WebSocket (messages + status)
│       │   │       └── AuthController.java        # Login/JWT
│       │   │
│       │   └── config/
│       │       ├── OwnClawConfig.java             # Main config model
│       │       ├── SecurityConfig.java            # Spring Security
│       │       └── WebSocketConfig.java           # WS configuration
│       │
│       └── resources/
│           ├── application.yaml                   # Spring Boot config
│           ├── db/
│           │   └── changelog/
│           │       ├── db.changelog-master.yaml   # Liquibase master changelog
│           │       ├── 001-initial-schema.sql     # Users, conversations, events, task_state
│           │       └── ...                        # Incremental migrations
│           └── static/                            # WebUI files
│
├── skills/
│   ├── manifest.json
│   └── core/
│       ├── send_email/
│       │   ├── v1/
│       │   │   ├── SKILL.yaml
│       │   │   ├── skill.py
│       │   │   └── requirements.txt
│       │   └── current -> v1                      # Symlink to active version
│       ├── browse_web/
│       ├── file_operations/
│       ├── shell_command/
│       ├── text_summarize/
│       ├── http_request/
│       └── schedule_task/
│
├── config/
│   └── ownclaw.yaml                              # Main configuration file
│
├── data/                                          # Runtime data (gitignored)
│   ├── ownclaw.db                                 # Main SQLite database
│   ├── plan_cache/                                # Cached plans (JSON files)
│   ├── event_log/                                 # Event log overflow (if SQLite too large)
│   └── users/                                     # Per-user data directories
│       └── {user_id}/
│           ├── profile.json
│           ├── preferences.json
│           ├── credentials.enc
│           ├── credential_grants.json
│           └── skills/
│
├── ARCHITECTURE.md                                # This file
└── README.md
```

---

## 12. Configuration

### 12.1 ownclaw.yaml

```yaml
ownclaw:
  # Server
  server:
    port: 8080
    host: 0.0.0.0

  # Local LLM (Executor — runs delegated plans via LocalExecutor)
  executor:
    url: http://localhost:11434
    model: qwen2.5:14b
    temperature: 0.3
    # no context-window setting: num_ctx is the model's own context_length, read from /api/show

  # Cloud LLM (Orchestrator — always drives main agent loop)
  mentor:
    provider: anthropic           # anthropic | openai
    anthropic_model: claude-opus-5-5
    anthropic_api_key: ${ANTHROPIC_API_KEY}
    model: gpt-4.1                # OpenAI's model and key, used when provider is openai
    api_key: ${OPENAI_API_KEY}
    temperature: 0.4

  # Task queue
  queue:
    max_concurrent_tasks: 5          # Total tasks running simultaneously
    max_queued_tasks: 50             # Reject if queue exceeds this
    priority_preemption: false       # P0 does not preempt running P1+ tasks (v1)

  # Telegram
  telegram:
    enabled: true
    bot_token: ${TELEGRAM_BOT_TOKEN}

  # Accounts: only the owner can create them (see 6.4)
  auth:
    owner: ${OWNCLAW_OWNER:}     # username; blank = the oldest account

  # Sandbox
  sandbox:
    isolation: auto              # auto | required | off -- SkillJail (§8.1); from .env only
    bwrap_path: /usr/bin/bwrap   # absolute; never looked up on PATH
    expose: []                   # host paths a jailed skill may still read
    stall_timeout: 120           # seconds without output before a container image build is killed; a skill's run uses its SKILL.yaml timeout (default 30)
    python_path: /usr/bin/python3

  # Skills
  skills:
    core_path: ./skills/core
    generated_path: ./skills/generated
    user_path: ./data/users/{user_id}/skills
    manifest_path: ./skills/manifest.json
    max_versions_kept: 5         # Old versions to retain per skill
    shared_venv_path: ./data/shared_venv
    per_skill_venv_path: ./data/skill_venvs

  # Database
  database:
    path: ./data/ownclaw.db
    # Schema migrations managed by Liquibase (changelogs in resources/db/changelog/)
```

---

## 13. Observability & UX Model

### 13.1 Design Principle: Chat-Centric

All system interaction happens through the chat interface. There is no separate admin panel, no log files to tail, no dashboards to check. The user sees everything they need in the same conversation where they issued the task.

### 13.2 Chat Status Messages

During task execution, the system sends concise status messages to the user's chat. These are **not** LLM-generated prose — they are structured template messages.

**Status message types**:

| Type | Example | When |
|------|---------|------|
| `queued` | "📋 Task queued (position 3, priority P1)" | Task enters queue |
| `started` | "⚙️ Starting: summarize emails" | Task begins execution |
| `step` | "→ Step 2/4: filtering unread emails" | Each plan step begins |
| `progress` | "⏳ Step 2/4: found 23 unread emails" | Skill sends progress update |
| `need_input` | "❓ … waiting for your answer" | The task stopped to ask the user; the answer starts the next task |
| `credential` | "🔑 Skill requests access to SMTP credentials. [Always/Once/Deny]" | Credential approval needed |
| `mentor` | "🧠 Escalating to Mentor for planning..." | Cloud LLM invoked |
| `completed` | "✅ Done: sent summary to john@example.com" | Task finished successfully |
| `failed` | "❌ Failed: SMTP connection refused. Shall I retry?" | Task failed |
| `rollback` | "⏪ Rolling back: deleted draft email" | Reversible step undone |

**Rules**:
- Status messages are excluded from LLM context (they don't consume tokens)
- Status messages use the `status` role in conversation storage

### 13.3 Event Log

Every significant system action is recorded in a structured event log (SQLite):

```sql
CREATE TABLE events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    timestamp DATETIME DEFAULT CURRENT_TIMESTAMP,
    user_id TEXT NOT NULL,
    task_id TEXT,
    event_type TEXT NOT NULL,      -- task.queued, task.started, step.started, 
                                   -- skill.executed, mentor.called, credential.granted,
                                   -- error.occurred, plan.cached, skill.version_changed
    severity TEXT NOT NULL,        -- info | warn | error
    summary TEXT NOT NULL,         -- Human-readable one-liner
    details JSON,                  -- Full structured data
    tokens_used INTEGER DEFAULT 0  -- Cloud tokens consumed by this event
);

CREATE INDEX idx_events_user_task ON events(user_id, task_id);
CREATE INDEX idx_events_type ON events(event_type);
```

### 13.4 User-Accessible Log Viewer

Users can query their own event log through chat commands:

- `/log [count|all] [page N]` — Recent events, newest first: the last 10 unless a count is given, and
  older ones a page at a time (`/log 10 page 2`) or all at once (`/log all`)
- `/log errors [count|all] [page N]` — Recent errors, the same way
- `/log tokens` — Token usage today

The WebUI may also render a simple event timeline alongside the chat, but the chat interface is the primary access method.

### 13.5 UX Flow Examples

**Simple task (cache hit, no Mentor)**:
```
User:  "Summarize my unread emails"
Bot:   ⚙️ Starting: summarize emails
Bot:   → Running skill: fetch_emails
Bot:   → Running skill: text_summarize  
Bot:   ✅ Done. You have 5 unread emails:
       1. Meeting tomorrow (from: boss@...)
       2. Invoice #4521 (from: vendor@...)
       ...
```

**Complex task (Mentor involved)**:
```
User:  "Set up a weekly report that emails me every Monday"
Bot:   📋 Task queued (P1)
Bot:   🧠 Escalating to Mentor for planning...
Bot:   ⚙️ Mentor created a 3-step plan:
       1. Create report_generator skill
       2. Schedule weekly trigger (Mon 9am)
       3. Test with a dry run
Bot:   → Step 1/3: generating skill...
Bot:   → Step 2/3: scheduling...
Bot:   → Step 3/3: dry run...
Bot:   🔑 Skill 'report_generator' requests SMTP credentials. [Always/Once/Deny]
User:  "Always"
Bot:   ✅ Done. Weekly email report scheduled for Monday 9:00 AM.
```

**Failed task with rollback**:
```
User:  "Send the quarterly report to the team"
Bot:   ⚙️ Starting: send quarterly report
Bot:   → Step 1/2: generating report...
Bot:   → Step 2/2: sending email...
Bot:   ❌ SMTP connection refused (step 2/2 failed)
Bot:   ⏪ Step 1 was reversible — cleaned up temp files
Bot:   Shall I retry, or would you like to check your SMTP settings?
```

---

## 14. MVP Scope

### Phase 1: Foundation (MVP)

- [x] Java/Spring Boot project scaffold
- [x] Ollama integration (Executor)
- [x] Single cloud provider (OpenAI) for Mentor
- [x] Task orchestrator: Executor classifies → Mentor plans → SkillRunner executes
- [x] Task queue (priority-based)
- [x] DAG plan format (steps with depends_on, on_fail)
- [x] Skill manifest + 3 core skills (shell_command, file_operations, http_request)
- [x] ProcessBuilder sandbox (Windows dev-friendly)
- [x] SQLite persistence (users, conversations, events)
- [x] Telegram bot (single user)
- [x] Conversation management (the whole chat, every message whole)
- [x] Simple WebUI (chat only, WebSocket)
- [x] **Event log + chat status messages (observability from day one)**
- [ ] **Credential grant approval flow (permanent/one-time/declined)** -- grants are recorded, not enforced (§8.3)
- [x] `/log` chat commands for event inspection
- [x] Confidence threshold bypass (skip Mentor for cached plans)

### Phase 2: Multi-User & Skills

- [x] Multi-user support with profiles + isolation
- [x] Credential vault (AES-256-GCM encrypted, per-user keys)
- [x] Token usage tracking
- [x] Skill generation (Mentor creates new skills)
- [x] Skill validation: syntax, and that it imports and defines run(), checked in the jail
- [x] Skill versioning (numbered dirs, regeneration/repair on failure; no automatic quarantine)
- [x] More core skills (send_email, browse_web, text_summarize)
- [x] ~~Conversation compression~~ (removed: a task reads its whole chat)
- [x] Feedback loop (Mentor reviews, max N rounds)
- [x] Plan cache (LRU, invalidation on skill changes)
- [x] User preferences (maintained by Executor, local LLM)
- [x] Skill interaction: a skill cannot wait on the user; a need_input result fails the run (§5.8)

### Phase 3: Polish & Hardening

- [x] MCP Bridge implementation (should work with our skills system alongside, but give us access to existing tools)
- [x] Bubblewrap sandbox (Linux production): SkillJail, §8.1 -- on once bubblewrap is installed on the host
- [ ] Multi-provider cloud LLM support (OpenAI, DeepSeek, Mistral)
- [ ] Skill generalization (merge similar skills)
- [ ] Teaching pipeline (Mentor → Executor knowledge transfer, distillation)
- [x] Long-running / deferred / scheduled tasks
- [ ] WebUI: event timeline, skill management, token usage dashboard
- [ ] Registration flow (invite codes, admin approval)
- [x] Prompt anti-bloat (bounded teaching log, periodic distillation)

### Phase 4: Advanced

- [ ] Per-user LoRA personality fine-tuning (Ollama supports custom models)
- [ ] Proactive suggestions (Executor notices patterns)
- [ ] Skill marketplace (share skills between OwnClaw instances)
- [ ] MCP (Model Context Protocol) integration for external tools
- [ ] Continuous monitoring skills (watch + alert patterns)

### Phase 5: Future Extensions

- [ ] Skill dependency graph (skills declare pairings, Executor uses for plan suggestions without Mentor)
- [ ] Conversation bookmarks (user marks key context points, survive compression as high-priority items)
- [ ] Dry-run mode ("plan this but don't execute" — user reviews/modifies plan before execution)
- [ ] Skill templates (Python code templates for common patterns: API caller, file processor, message sender — Mentor fills in, reduces generation failures)
- [ ] Multi-agent plans (two Executor personas for research tasks: one finds sources, one critiques)
- [ ] Voice interface (Telegram voice messages → Whisper transcription → same pipeline)
- [ ] Federated skill sharing (pull skills from a shared registry across OwnClaw instances)
- [ ] Rollback chains (automatic reverse-execution of completed reversible steps when later step fails)
- [ ] Cost analytics (`/cost` command — daily/weekly/monthly cloud LLM costs by task category)
- [ ] Confidence self-calibration (automatic threshold tuning based on accumulated success data, see §4.9)

### Testing Strategy

Testing will be **manual + observability-driven** (no automated test suite initially):

- Every action is logged in the event log — failures are visible immediately
- Chat status messages give the user real-time feedback on what's happening
- `/log errors` surfaces issues quickly
- The structured event log serves as a post-mortem audit trail
- When the system matures, automated tests may be added for regression, but the priority is a tight manual feedback loop with good observability

---

## 15. Open Questions

1. **Executor model selection**: Qwen 2.5 14B vs Llama 3.x vs Mistral — need benchmarking for structured output reliability at this size. The model must reliably output JSON plans and skill matching decisions.

2. **Streaming**: Should task execution stream partial results to the user, or only deliver final results? Current design: status messages stream progress, but final result is delivered as a single message.

3. **WebUI framework**: React (richer UX) vs HTMX/Alpine (simpler, less build tooling) vs plain JS? The chat-centric design minimizes WebUI complexity — even a basic WebSocket chat could suffice for MVP.

4. **Plan cache sharing**: Should plan cache be per-user or global? Similar tasks from different users could share plans, but user-specific preferences might make plans non-transferable.

5. **Skill trust levels**: Should user-created skills have different trust levels than Mentor-generated ones? Neither goes through a credential approval flow today (§8.3): each gets every credential it declares.

---

## 16. Key Risks & Mitigations

| Risk | Impact | Mitigation |
|------|--------|-----------|
| 7-14B model unreliable at structured output | Plans fail, skills mismatch | Constrained output (JSON mode), retry with examples, fallback to Mentor |
| Skill generation produces buggy code | Failed tasks, security issues | Syntax and load checks in the jail before a skill is kept, the critic, the previous version restored when a check fails |
| User data leakage between profiles | Privacy violation | Per-user encryption, isolated SQLite queries, audit logs |
| Ollama not available / model too large | System non-functional | Health check on startup, graceful degradation, model recommendations |
| Ollama serialization bottleneck | Slow task throughput | Queue priority ensures important tasks go first; cloud-only tasks bypass Ollama |
| Skill regression after update | Tasks break silently | Versioned rollback, old versions retained, event log tracks version changes |
| Credential escalation via Mentor-generated skill | Unauthorized access | Planned: explicit user approval per credential per skill, extra warning for new skills (§8.3, not implemented) |
| Teaching log / prompt bloat over time | Executor performance degrades | Bounded teaching log (30 entries), periodic distillation, skills absorb knowledge into code |
| Plan cache stale after skill update | Wrong plan executed | Cache invalidation on skill manifest change, TTL expiry |
| Misclassification (Executor routes wrong) | Task fails or is suboptimal | Feedback loop — Mentor reviews failures, teaches Executor, improves confidence over time |
| System crash mid-task | Partial execution, data loss | Task state persisted per step, automatic recovery on restart (§9.4) |
| Ollama/cloud intermittent failures | Degraded availability | Circuit breaker pattern, graceful degradation, offline mode (§9) |
