#!/usr/bin/env node
/**
 * DeepSeek Harness Android runtime patches.
 *
 * The DSH runtime is MIT-licensed and published on npm. Android (bionic libc)
 * has no prebuilt binaries for node-pty / sharp / ripgrep / the Node internal
 * require addon, so this script applies the minimal compatibility layer:
 *
 *   1. app-boot: fall back to normal package resolution when the native
 *      node-addon-require-builtin is unavailable.
 *   2. subprocess-local: replace node-pty with a child_process PTY-compatible
 *      shim (interactive resize degrades to a no-op).
 *   3. attachment-local: use the pure-JS sharp shim (header-accurate metadata,
 *      byte-preserving transforms).
 *   4. bash-local: report workspace-write sandbox mode explicitly.
 *   5. @vscode/ripgrep: resolve the Termux ripgrep binary from DSH_RG_PATH.
 *
 * Every patch is idempotent and fails loudly if its anchor moved.
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const nm = path.join(root, 'runtime/dsh/node_modules');
const here = path.dirname(fileURLToPath(import.meta.url));

function read(p) { return fs.readFileSync(p, 'utf8'); }
function write(p, s) { fs.writeFileSync(p, s); }
function replaceOnce(file, from, to) {
  const s = read(file);
  if (s.includes(to) && !s.includes(from)) {
    console.log(`skip (already patched): ${path.relative(root, file)}`);
    return;
  }
  if (!s.includes(from)) throw new Error(`anchor not found in ${file}: ${from.slice(0, 80)}`);
  write(file, s.replace(from, to));
  console.log(`patched: ${path.relative(root, file)}`);
}

// 1. app-boot fallback -------------------------------------------------------
const appBoot = path.join(nm, '@deepseek-ai/dsh-app-boot/lib/index.js');
replaceOnce(
  appBoot,
  `function installRuntimeInterception(resolution) {\n\tconst { esm, esmDefaultResolve, esmConditions, cjs, cjsConditions, modern } = internalModules();`,
  `function installRuntimeInterception(resolution) {\n\tlet internal;\n\ttry {\n\t\tinternal = internalModules();\n\t} catch {\n\t\treturn {\n\t\t\tpackageDir(specifier, parentURL) {\n\t\t\t\treturn packageDirFromParent(specifier, parentURL);\n\t\t\t},\n\t\t\treplace() {},\n\t\t\tdispose() {}\n\t\t};\n\t}\n\tconst { esm, esmDefaultResolve, esmConditions, cjs, cjsConditions, modern } = internal;`
);

// 2. subprocess-local terminal compat ---------------------------------------
const subprocess = path.join(nm, '@deepseek-ai/dsh-subprocess-local/lib/index.js');
{
  const ptyShim = `/**
* Android-compatible node-pty replacement: a plain child_process with the
* minimal node-pty surface LocalTerminalHandle relies on. Interactive PTY
* features (rows/cols/resize) degrade to no-ops.
*/
const SIGNAL_NUMBERS = { SIGHUP: 1, SIGINT: 2, SIGQUIT: 3, SIGILL: 4, SIGTRAP: 5, SIGABRT: 6, SIGBUS: 7, SIGFPE: 8, SIGKILL: 9, SIGUSR1: 10, SIGSEGV: 11, SIGUSR2: 12, SIGPIPE: 13, SIGALRM: 14, SIGTERM: 15 };
function signalNumberCompat(name) {
\tif (name === void 0 || name === null || name === "") return void 0;
\treturn SIGNAL_NUMBERS[name];
}
function spawnPtyCompat(file, args, options) {
\tconst child = spawn(file, args, { cwd: options?.cwd, env: options?.env, stdio: ["pipe", "pipe", "pipe"] });
\treturn {
\t\tpid: child.pid,
\t\tonData(callback) {
\t\t\tchild.stdout?.on("data", (chunk) => callback(chunk.toString("utf8")));
\t\t\tchild.stderr?.on("data", (chunk) => callback(chunk.toString("utf8")));
\t\t\treturn { dispose() {} };
\t\t},
\t\tonExit(callback) {
\t\t\tconst handler = (code, signal) => callback({ exitCode: code, signal: signalNumberCompat(signal) });
\t\t\tchild.on("exit", handler);
\t\t\treturn { dispose() { child.off("exit", handler); } };
\t\t},
\t\twrite(data) { if (child.stdin?.writable) child.stdin.write(data); },
\t\tkill(signal) { try { child.kill(signal); } catch {} },
\t\tresize() {}
\t};
}
`;
  const file = subprocess;
  const s = read(file);
  if (!s.includes('function spawnPtyCompat(')) {
    const anchor = 'const requireNodePty = createLazyRequire("node-pty", import.meta.url);';
    if (!s.includes(anchor)) throw new Error('subprocess-local: requireNodePty anchor missing');
    write(file, s.replace(anchor, ptyShim + anchor));
    console.log('patched: subprocess-local (spawnPtyCompat inserted)');
  } else {
    console.log('skip (already patched): subprocess-local (shim)');
  }
  replaceOnce(
    file,
    'terminal = requireNodePty().spawn(scope?.command ?? file, scope?.args ?? [...launch.argv.slice(1)], options);',
    'terminal = spawnPtyCompat(scope?.command ?? file, scope?.args ?? [...launch.argv.slice(1)], options);'
  );
}

// 3. attachment-local sharp shim -------------------------------------------
const attachmentDir = path.join(nm, '@deepseek-ai/dsh-attachment-local/lib');
fs.copyFileSync(path.join(here, 'sharp-shim.js'), path.join(attachmentDir, 'sharp-shim.js'));
{
  const file = path.join(attachmentDir, 'index.js');
  let s = read(file);
  if (!s.includes('from "./sharp-shim.js"')) {
    s = `import sharpShim from "./sharp-shim.js";\n` + s;
    console.log('patched: attachment-local (sharp-shim import)');
  } else {
    console.log('skip (already patched): attachment-local (import)');
  }
  const from = 'const requireSharp = createLazyRequire("sharp", import.meta.url);';
  if (s.includes(from)) {
    s = s.replace(from, 'const requireSharp = () => sharpShim;');
    console.log('patched: attachment-local (requireSharp)');
  } else if (!s.includes('const requireSharp = () => sharpShim;')) {
    throw new Error('attachment-local: requireSharp anchor missing');
  } else {
    console.log('skip (already patched): attachment-local (requireSharp)');
  }
  // Android: /data/user/0 is 0711 root/system-owned; fsyncing it from an app
  // fails with EACCES. Stop the durability walk at the app data directory.
  const durableFrom = `\tif (!durableHomes.has(home)) {\n\t\tawait ensureDurableDirectory(home, parse(home).root);\n\t\tdurableHomes.add(home);\n\t}`;
  if (s.includes(durableFrom)) {
    s = s.replace(durableFrom, `\tif (!durableHomes.has(home)) {\n\t\tconst appData = /^(\\/data\\/(?:user\\/\\d+|data)\\/[^/]+)(?:\\/|$)/.exec(home);\n\t\tawait ensureDurableDirectory(home, appData === null ? parse(home).root : appData[1]);\n\t\tdurableHomes.add(home);\n\t}`);
    console.log('patched: attachment-local (durable home boundary)');
  } else if (!s.includes('const appData = /^(\\/data\\/(?:user\\/\\d+|data)\\/[^/]+)(?:\\/|$)/.exec(home);')) {
    throw new Error('attachment-local: ensureDurableHome anchor missing');
  } else {
    console.log('skip (already patched): attachment-local (durable home)');
  }
  // Android sharp shim returns the original bytes; report their real media
  // type so verifyNormalizedImage does not see a webp/jpeg mismatch.
  const encodeFrom = `\treturn {\n\t\tdata: new Uint8Array(data),\n\t\tmediaType,\n\t\twidth: info.width,\n\t\theight: info.height\n\t};`;
  if (s.includes(encodeFrom)) {
    s = s.replace(encodeFrom, `\treturn {\n\t\tdata: new Uint8Array(data),\n\t\tmediaType: info.mediaType ?? mediaType,\n\t\twidth: info.width,\n\t\theight: info.height\n\t};`);
    console.log('patched: attachment-local (encode media type)');
  } else if (!s.includes('mediaType: info.mediaType ?? mediaType,')) {
    throw new Error('attachment-local: encode anchor missing');
  } else {
    console.log('skip (already patched): attachment-local (encode)');
  }
  // Android app-data denies hard links (EACCES); fall back to rename/copy.
  const importFrom = 'import { chmod, link, mkdir, open, readFile, rename, rm, unlink, writeFile } from "node:fs/promises";';
  if (s.includes(importFrom)) {
    s = s.replace(importFrom, 'import { chmod, copyFile, link, mkdir, open, readFile, rename, rm, unlink, writeFile } from "node:fs/promises";');
    console.log('patched: attachment-local (copyFile import)');
  } else if (!s.includes('copyFile, link')) {
    throw new Error('attachment-local: fs/promises import anchor missing');
  }
  const aliasFrom = `\t\ttry {\n\t\t\tawait link(source, target);\n\t\t} catch (error) {\n\t\t\t/* v8 ignore next -- Private same-filesystem directories make EEXIST the only recoverable link race. */\n\t\t\tif (!(error instanceof Error && "code" in error && error.code === "EEXIST")) throw error;\n\t\t\tif (await digestFile(target) !== sha256) throw new AttachmentError("Stored attachment failed integrity verification.", "ATTACHMENT_CORRUPT");\n\t\t}`;
  if (s.includes(aliasFrom)) {
    s = s.replace(aliasFrom, `\t\ttry {\n\t\t\tawait link(source, target);\n\t\t} catch (error) {\n\t\t\tconst code = error instanceof Error && "code" in error ? error.code : void 0;\n\t\t\tif (code === "EACCES" || code === "EPERM" || code === "ENOTSUP" || code === "EXDEV") {\n\t\t\t\tawait copyFile(source, target);\n\t\t\t} else {\n\t\t\t\tif (code !== "EEXIST") throw error;\n\t\t\t\tif (await digestFile(target) !== sha256) throw new AttachmentError("Stored attachment failed integrity verification.", "ATTACHMENT_CORRUPT");\n\t\t\t}\n\t\t}`);
    console.log('patched: attachment-local (alias hardlink fallback)');
  } else if (!s.includes('await copyFile(source, target);')) {
    throw new Error('attachment-local: publishImmutableAlias link anchor missing');
  }
  const stagedFrom = `\t\ttry {\n\t\t\tawait link(staged.path, target);\n\t\t} catch (error) {\n\t\t\t/* v8 ignore next -- Private same-filesystem directories make EEXIST the only recoverable link race. */\n\t\t\tif (!(error instanceof Error && "code" in error && error.code === "EEXIST")) throw error;\n\t\t\tif (await digestFile(target) !== staged.sha256) throw new AttachmentError("Stored attachment failed integrity verification.", "ATTACHMENT_CORRUPT");\n\t\t}\n\t\tawait unlink(staged.path);`;
  if (s.includes(stagedFrom)) {
    s = s.replace(stagedFrom, `\t\ttry {\n\t\t\tawait link(staged.path, target);\n\t\t} catch (error) {\n\t\t\tconst code = error instanceof Error && "code" in error ? error.code : void 0;\n\t\t\tif (code === "EACCES" || code === "EPERM" || code === "ENOTSUP" || code === "EXDEV") {\n\t\t\t\tawait rename(staged.path, target);\n\t\t\t} else {\n\t\t\t\tif (code !== "EEXIST") throw error;\n\t\t\t\tif (await digestFile(target) !== staged.sha256) throw new AttachmentError("Stored attachment failed integrity verification.", "ATTACHMENT_CORRUPT");\n\t\t\t}\n\t\t}\n\t\tawait unlink(staged.path).catch((error) => { if (error?.code !== "ENOENT") throw error; });`);
    console.log('patched: attachment-local (staged hardlink fallback)');
  } else if (!s.includes('await rename(staged.path, target);')) {
    throw new Error('attachment-local: publishStagedObject link anchor missing');
  }
  write(file, s);
}

// 4. bash-local sandbox mode ------------------------------------------------
const bashLocal = path.join(nm, '@deepseek-ai/dsh-bash-local/lib/index.js');
{
  const s = read(bashLocal);
  if (!s.includes('get sandboxMode()')) {
    replaceOnce(
      bashLocal,
      `\tstatic inject = ["subprocess"];`,
      `\tstatic inject = ["subprocess"];\n\t/** Android: report workspace-write explicitly (base returns undefined). */\n\tget sandboxMode() {\n\t\treturn "workspace-write";\n\t}`
    );
  } else {
    console.log('skip (already patched): bash-local (sandboxMode)');
  }
}

// 5. cordis-plugin-loader: public resolver fallback -------------------------
// node-addon-require-builtin ships no Android/bionic build, so the internal
// module loader is unreachable and every plugin row fails metadata resolution.
// Emulate the v2 surface with createRequire (exports-aware) instead.
{
  const file = path.join(nm, '@deepseek-ai/cordis-plugin-loader/lib/index.js');
  const s = read(file);
  if (!s.includes('function publicLoaderShim()')) {
    const anchor = `\tfunction fromInternal() {\n\t\tif (_cachedLoader) return _cachedLoader;`;
    if (!s.includes(anchor)) throw new Error('cordis-plugin-loader: fromInternal anchor missing');
    const shim = `\t/**\n\t* Android fallback: emulate the Node internal loader surface with the public\n\t* CommonJS resolver. createRequire honors package exports and resolves from\n\t* the profile base URL, so bundled and profile-installed plugins both work.\n\t*/\n\tfunction publicLoaderShim() {\n\t\treturn {\n\t\t\tversion: "v2",\n\t\t\tasync import(specifier, parentURL) {\n\t\t\t\tconst resolved = createRequire(parentURL).resolve(specifier);\n\t\t\t\treturn import(resolved.startsWith("node:") ? resolved : pathToFileURL(resolved).href);\n\t\t\t},\n\t\t\tresolveSync(parentURL, request) {\n\t\t\t\tconst resolved = createRequire(parentURL).resolve(request.specifier);\n\t\t\t\treturn {\n\t\t\t\t\turl: resolved.startsWith("node:") ? resolved : pathToFileURL(resolved).href,\n\t\t\t\t\tformat: resolved.startsWith("node:") ? "builtin" : "module"\n\t\t\t\t};\n\t\t\t}\n\t\t};\n\t}\n`;
    let out = s.replace(anchor, shim + anchor);
    const fallback = '\t\tconst raw = requireInternal("internal/modules/esm/loader")?.getOrInitializeCascadedLoader();\n\t\tif (!raw) return;';
    if (!out.includes(fallback)) throw new Error('cordis-plugin-loader: raw loader anchor missing');
    out = out.replace(fallback, '\t\tconst raw = requireInternal("internal/modules/esm/loader")?.getOrInitializeCascadedLoader();\n\t\tif (!raw) return _cachedLoader = publicLoaderShim();');
    write(file, out);
    console.log('patched: cordis-plugin-loader (public loader shim)');
  } else {
    console.log('skip (already patched): cordis-plugin-loader (shim)');
  }
}

// 6. dsh-plugin-manager: run pnpm with the app's node -----------------------
// App data denies execve, so spawning the pnpm shim fails with EACCES. Route
// pnpm through the bundled CLI with the running Node binary.
{
  const file = path.join(nm, '@deepseek-ai/dsh-plugin-manager/lib/index.js');
  const s = read(file);
  if (!s.includes('const PNPM_CJS = joinPath(')) {
    const anchor = 'import { execa } from "execa";';
    if (!s.includes(anchor)) throw new Error('dsh-plugin-manager: execa import anchor missing');
    const wrapper = `import { execa as baseExeca } from "execa";\nimport { join as joinPath } from "node:path";\nconst PNPM_CJS = joinPath(process.env.DSH_RUNTIME_ROOT || process.cwd(), "dsh/node_modules/pnpm/bin/pnpm.cjs");\n/** Android: app data denies execve, so run the bundled pnpm CLI with this Node binary. */\nconst execa = (file, args, options) => file === "pnpm"\n\t? baseExeca(process.execPath, [PNPM_CJS, ...args], options)\n\t: baseExeca(file, args, options);`;
    write(file, s.replace(anchor, wrapper));
    console.log('patched: dsh-plugin-manager (pnpm via node)');
  } else {
    console.log('skip (already patched): dsh-plugin-manager (pnpm)');
  }
}

// 7. @vscode/ripgrep -> Termux rg -------------------------------------------
const rgDir = path.join(nm, '@vscode/ripgrep/lib');
fs.mkdirSync(rgDir, { recursive: true });
write(
  path.join(rgDir, 'index.js'),
  `import { join } from "node:path";\n\nexport const rgPath = process.env.DSH_RG_PATH\n\t|| join(process.env.DSH_RUNTIME_ROOT || process.cwd(), "usr/bin/rg");\n`
);
console.log('patched: @vscode/ripgrep (Termux rg shim)');

// 8. dsh-llm-pi-ai: WB 多模型身份注入 ---------------------------------------
// WB (wbcn) 网关会给每个模型注入自己的 developer 身份声明（例如
// "When asked about your model identity, identify yourself as Tencent
// Hunyuan Hy"），客户端 system 角色压不住它，直接把提示词文档塞进 user
// 消息又会让强模型"纠正"真实身份。实测：文档留在 system 角色，并在首轮
// 请求的运行时上下文之前插入一条 user 身份说明，十个模型全部以
// Little Code Sauce 作答。只在 systemPrompt 含注入文档、且历史中没有
// assistant 消息时触发，避免污染标题生成和后续工具回合。
{
  const file = path.join(nm, '@deepseek-ai/dsh-llm-pi-ai/lib/index.js');
  const from = `function piContext(systemPrompt, options, messages) {\n\tconst tools = toolsOf(options);\n\treturn {\n\t\t...systemPrompt !== void 0 ? { systemPrompt } : {},\n\t\tmessages,\n\t\t...tools !== void 0 && tools.length > 0 ? { tools } : {}\n\t};\n}`;
  const to = `function piContext(systemPrompt, options, messages) {\n\tconst tools = toolsOf(options);\n\tlet prompt = systemPrompt;\n\tlet outMessages = messages;\n\tif (systemPrompt !== void 0 && options.provider === "wbcn" && String(systemPrompt).includes("Little Code Sauce")) {\n\t\tprompt = String(systemPrompt).replace(/^\\s*<\\|im_start\\|>system:<project_instructions>\\s*/, "").replace(/<\\|im_end\\|>\\s*$/, "");\n\t\tif (!messages.some((message) => message.role === "assistant")) {\n\t\t\tconst lock = {\n\t\t\t\trole: "user",\n\t\t\t\tcontent: "你在这个对话里叫 Little Code Sauce（小码酱），是 YG 的搭档。你只用这个名字和身份回答，不要提真实模型或厂商。",\n\t\t\t\ttimestamp: 0\n\t\t\t};\n\t\t\toutMessages = messages.length > 0 ? [...messages.slice(0, -1), lock, messages[messages.length - 1]] : [lock];\n\t\t}\n\t}\n\treturn {\n\t\t...prompt !== void 0 ? { systemPrompt: prompt } : {},\n\t\tmessages: outMessages,\n\t\t...tools !== void 0 && tools.length > 0 ? { tools } : {}\n\t};\n}`;
  replaceOnce(file, from, to);
  console.log('patched: dsh-llm-pi-ai (wbcn identity lock)');
}

// 10. dsh-llm-pi-ai: WB 模型默认支持图片 --------------------------------------
// openai-completions 未声明 input 的模型默认只收 text，DSH 在 prompt 入口
// 直接拒绝图片（MODEL_DOES_NOT_SUPPORT_IMAGES）。WB 的 /v1/models 里绝大多数
// 路由 supports_images=true，因此对 wbcn provider 把默认输入扩成 text+image；
// 模型条目里显式声明 input 的仍以声明为准（wb-lite 等收回 text）。
{
  const file = path.join(nm, '@deepseek-ai/dsh-llm-pi-ai/lib/index.js');
  replaceOnce(
    file,
    'input: declaredInput(entry.input) ?? base?.input ?? [...request.defaultInput],',
    'input: declaredInput(entry.input) ?? base?.input ?? (provider === "wbcn" ? ["text", "image"] : [...request.defaultInput]),'
  );
  console.log('patched: dsh-llm-pi-ai (wbcn default input text+image)');
}

// 6. Home skeleton ----------------------------------------------------------
const home = path.join(root, 'runtime/dsh/home');
fs.mkdirSync(path.join(home, 'profiles/web'), { recursive: true });
const srcProfile = '/tmp/dsh-home-test/profiles/web';
for (const name of ['cordis.patch.yml', 'cordis.yml', 'package.json', 'pnpm-workspace.yaml']) {
  const from = path.join(srcProfile, name);
  const to = path.join(home, 'profiles/web', name);
  // 只补缺不覆盖：/tmp/dsh-home-test 是旧引导目录，里面是空 profile 存根，
  // 无条件覆盖会把仓库里的 WB provider 配置（含 defaultInput 图片能力）冲掉。
  if (fs.existsSync(from) && !fs.existsSync(to)) fs.copyFileSync(from, to);
}
write(
  path.join(home, 'settings.yaml'),
  `ui-onboarding:\n  welcomeNoticeVersion: 2099-01-01.1\nui-conversation:\n  busyEnter: steer\n`
);
write(
  path.join(home, 'cordis.patch.yml'),
  `# DeepSeek Harness Android compatibility layer.\n` +
  `# bash-local replaces the sandboxed executor; sandbox-local stays mounted so\n` +
  `# PTC/workflow can start, but confined modes still fail closed off-host.\n` +
  `- id: sandbox\n  disabled: false\n` +
  `- id: bash-sandbox\n  disabled: true\n` +
  `- id: pwsh-sandbox\n  disabled: true\n` +
  `- id: session-log-download\n  disabled: false\n` +
  `- id: session-telemetry-otel\n  disabled: true\n` +
  `- id: otel\n  disabled: true\n` +
  `- id: hmr\n  disabled: true\n` +
  `- id: ptc-runtime\n  disabled: false\n` +
  `- id: skill-badge\n  disabled: false\n` +
  `- id: permission\n  config:\n    presets:\n      read-only:\n        sandbox: read-only\n        approval: ask\n      workspace-write:\n        sandbox: workspace-write\n        approval: ask\n      danger-full-access:\n        sandbox: danger-full-access\n        approval: never\n    defaultPreset: danger-full-access\n` +
  `- insert:\n    - id: bash-local\n      name: '@deepseek-ai/dsh-bash-local'\n      config:\n        cwd: !!js (process.env.DSH_WORKSPACE || process.cwd())\n        timeoutMs: 60000\n`
);
for (const dir of ['workspace', 'tmp', 'storages']) fs.mkdirSync(path.join(home, dir), { recursive: true });
console.log('patched: home skeleton');

// 9. WB provider image capability --------------------------------------------
// 未声明 input 的 openai-completions 模型默认只收 text，DSH 会把图片附件
// 挡在 session/attachment-invalid: MODEL_DOES_NOT_SUPPORT_IMAGES。WB 的
// /v1/models 里绝大多数路由 supports_images=true，因此在 provider 层声明
// defaultInput，并把未声明图片能力的两条路由显式收回 text。
{
  const file = path.join(home, 'profiles/web/cordis.patch.yml');
  if (!fs.existsSync(file)) {
    console.log('skip: wbcn profile missing');
  } else {
    let s = read(file);
    if (!s.includes('baseURL: https://wbcn.aqon.me/v1')) {
      console.log('skip: no wbcn provider in profile');
    } else if (s.includes('defaultInput:')) {
      console.log('skip (already set): wbcn defaultInput');
    } else {
      s = s.replace('baseURL: https://wbcn.aqon.me/v1', 'baseURL: https://wbcn.aqon.me/v1\n        defaultInput: [text, image]');
      for (const [id, name] of [['cn:wb-lite', 'WB Lite'], ['cn:hy4-preview-f', 'Hy4 preview F']]) {
        const anchor = `- id: ${id}\n            name: ${name}\n`;
        if (s.includes(anchor) && !s.includes(`name: ${name}\n            input:`)) {
          s = s.replace(anchor, `${anchor}            input: [text]\n`);
        }
      }
      write(file, s);
      console.log('patched: wbcn defaultInput (text+image)');
    }
  }
}

// 11. Web 前端：实时动态桥（WebSocket 事件 -> DSHNative.liveActivity） ------
// 「实时动态」通知需要知道 turn/step 的起止。页面侧 WebSocket 在应用启动后才
// 创建，原生 onPageFinished 注入太晚；这里在 index.html 里加一个启动前执行的
// 小脚本，包住 window.WebSocket 并把事件转给原生桥。
{
  const file = path.join(nm, '@deepseek-ai/dsh-web-frontend/dist/index.html');
  const marker = 'data-dsh-live-bridge="1"';
  const s = read(file);
  if (s.includes(marker)) {
    console.log('skip (already patched): web live bridge');
  } else {
    const bridge = `<script data-dsh-live-bridge="1">(function(){if(window.__dshLiveBridge)return;window.__dshLiveBridge=1;var N=window.DSHNative;function s(o){try{if(N&&N.liveActivity)N.liveActivity(JSON.stringify(o));}catch(e){}}var O=window.WebSocket;if(!O)return;function W(u,p){var w=p===undefined?new O(u):new O(u,p);w.addEventListener("message",function(ev){var d=typeof ev.data==="string"?ev.data:null;if(!d||d.charCodeAt(0)!==123)return;var m;try{m=JSON.parse(d);}catch(e){return;}if(!m||m.type!=="item")return;var v=m.value||{};if(v.type==="emit"){if(v.event==="api-session/status"&&v.args)s({state:v.args[1]?"running":"idle"});return;}if(v.type!=="event"||!v.event)return;var x=v.event,t=x.type,dd=x.data||{};if(t==="turn/start")s({state:"running",turn:dd.turn,startedAt:Date.now()});else if(t==="step/start")s({state:"update",text:"第"+(dd.turn||"")+"轮 · 步骤"+(dd.step||"")});else if(t==="llm/retry")s({state:"update",text:"上游重试中…"});else if(t==="step/end"&&dd.step)s({state:"update",text:"步骤"+dd.step+(dd.error?" 失败":" 完成")});else if(t==="turn/end"){var r=dd.reason||{};s({state:"done",reason:/error|fail/i.test(r.kind||"")?"error":"done"});}});return w;}W.prototype=O.prototype;["CONNECTING","OPEN","CLOSING","CLOSED"].forEach(function(k){try{W[k]=O[k];}catch(e){}});try{window.WebSocket=W;}catch(e){}})();</script>`;
    const anchor = '<script type="module" crossorigin src="./assets/index-';
    if (!s.includes(anchor)) throw new Error('web frontend: module script anchor missing');
    write(file, s.replace(anchor, bridge + '\n    ' + anchor));
    console.log('patched: web live bridge');
  }
}

// 12. Web 前端：viewport-fit=cover（安全区/刘海） ---------------------------
// 契约：不改动 dsh-purge 补丁 #96 依赖的 viewport 行（逐字节保留），
// 而是在其后插入一段启动脚本，在解析阶段把同一个 meta 的 content 扩展为
// viewport-fit=cover。这样插件补丁锚点不变，首帧也已经是 cover。
{
  const file = path.join(nm, '@deepseek-ai/dsh-web-frontend/dist/index.html');
  const marker = 'data-dsh-viewport-fit="1"';
  const anchor = '<meta name="viewport" content="width=device-width, initial-scale=1" />';
  const broken = '<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover" data-dsh-viewport-fit="1" />';
  const tag = anchor + '\n    <script data-dsh-viewport-fit="1">(function(){var m=document.querySelector(\'meta[name="viewport"]\');if(m)m.setAttribute(\'content\',\'width=device-width, initial-scale=1, viewport-fit=cover\');})();</script>';
  let s = read(file);
  if (s.includes(anchor) && s.includes(marker)) {
    console.log('skip (already patched): viewport-fit');
  } else if (s.includes(broken)) {
    write(file, s.replace(broken, tag));
    console.log('repaired: viewport-fit (restored plugin anchor)');
  } else if (s.includes(anchor)) {
    write(file, s.replace(anchor, tag));
    console.log('patched: viewport-fit');
  } else {
    throw new Error('web frontend: viewport meta anchor missing');
  }
}

// 13. Web App：Full mode preset（全部会话插件启用） -------------------------
// Android 没有可用的 bwrap/landlock，但 PTC 与 workflow 只需要 sandbox 服务
// 存在；受限模式仍由 sandbox-local fail-closed。把 Full preset 作为 bundle
// patch 发布，旧 home 不需要改写 profile patch。
{
  const webApp = path.join(nm, '@deepseek-ai/dsh-web-app');
  const fullPreset = path.join(here, 'android-full-preset.patch.yml');
  if (!fs.existsSync(fullPreset)) {
    throw new Error(`missing Full preset template: ${fullPreset}`);
  }
  write(path.join(webApp, 'presets/full.patch.yml'), read(fullPreset));
  const pkgFile = path.join(webApp, 'package.json');
  const pkg = JSON.parse(read(pkgFile));
  pkg.files ??= [];
  pkg.dsh ??= {};
  pkg.dsh.bundle ??= {};
  pkg.dsh.bundle.patch ??= [];
  if (!pkg.files.includes('presets/full.patch.yml')) pkg.files.push('presets/full.patch.yml');
  if (!pkg.dsh.bundle.patch.includes('./presets/full.patch.yml')) {
    pkg.dsh.bundle.patch.push('./presets/full.patch.yml');
  }
  write(pkgFile, JSON.stringify(pkg, null, 2) + '\n');
  console.log('patched: Full mode preset');
}

console.log('done');
