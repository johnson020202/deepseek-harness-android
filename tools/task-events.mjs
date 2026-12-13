import fs from 'node:fs';
import path from 'node:path';

// Embedded in the host, not in a browser tab. Only write fixed state words,
// timestamps and counters. Never persist agent IDs, prompts or output.
function observeTasks(ctx, file, write, rename) {
  if (!file) return;
  const active = new Set();
  let startedAt = 0;
  let failed = false;
  function publish(state, step) {
    try {
      write(file + '.tmp', JSON.stringify({ state, startedAt, step, count: active.size }), {mode: 0o600});
      rename(file + '.tmp', file);
    } catch { /* notification I/O must not disrupt the engine */ }
  }
  function end(id) {
    if (!active.delete(id)) return;
    publish(active.size ? 'running' : failed ? 'error' : 'done');
  }
  ctx.on('agent/status', ({ agent, status }) => {
    if (status !== 'running') return end(agent.id);
    if (!active.size) { startedAt = Date.now(); failed = false; }
    active.add(agent.id);
    publish('running');
  });
  ctx.on('agent/disposed', ({ agent }) => end(agent.id));
  ctx.on('agent/error', ({ agent }) => { if (active.has(agent.id)) failed = true; });
  ctx.on('session/event', (session, event) => {
    if (!active.has(session.id)) return;
    if (event.type === 'step/start') publish('step', Number(event.data?.step) || 0);
    if (event.type === 'llm/retry') publish('retry');
    if (event.type === 'turn/end' && /error|fail/i.test(event.data?.reason?.kind || '')) failed = true;
  });
}

export function patchTaskEvents(nm) {
  const file = path.join(nm, '@deepseek-ai/dsh-api-session-controller/lib/index.js');
  const src = fs.readFileSync(file, 'utf8');
  const anchor = 'ctx.on("agent/status", ({ agent, status }) => {';
  if (src.includes('process.env.DSH_TASK_STATE')) return;
  if (src.split(anchor).length !== 2) throw new Error('DSH agent/status anchor changed');
  const imports = 'import { writeFileSync as dshWrite, renameSync as dshRename } from "node:fs";\n';
  const hook = '(' + observeTasks.toString() + ')(ctx, process.env.DSH_TASK_STATE, dshWrite, dshRename);\n';
  fs.writeFileSync(file, imports + src.replace(anchor, () => hook + anchor));
}
