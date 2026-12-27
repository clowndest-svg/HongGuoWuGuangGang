// SPDX-License-Identifier: GPL-3.0-only
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

import afterPack, {
  DEFAULT_KEEP_LOCALES,
  pruneLocalesDir,
} from '../scripts/prune-locales.cjs';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const desktopRoot = path.resolve(__dirname, '..');

async function withTempDir(fn) {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), 'hg-prune-locales-'));
  try {
    return await fn(dir);
  } finally {
    await fs.rm(dir, { recursive: true, force: true });
  }
}

test('pruneLocalesDir keeps zh-CN.pak and en-US.pak (case-insensitive) and removes other .pak files', async () => {
  await withTempDir(async (tmpDir) => {
    const localesDir = path.join(tmpDir, 'locales');
    await fs.mkdir(localesDir, { recursive: true });

    const keptFiles = {
      'zh-CN.pak': Buffer.alloc(1024, 0x11),
      'en-US.pak': Buffer.alloc(2048, 0x22),
    };
    const removedFiles = {
      'af.pak': Buffer.alloc(4096, 0x33),
      'fr.pak': Buffer.alloc(8192, 0x44),
      'ja.pak': Buffer.alloc(16384, 0x55),
      'KO.PAK': Buffer.alloc(512, 0x66),
    };

    for (const [name, data] of Object.entries({ ...keptFiles, ...removedFiles })) {
      await fs.writeFile(path.join(localesDir, name), data);
    }

    const result = await pruneLocalesDir(localesDir);

    assert.deepEqual(result.kept, ['en-US.pak', 'zh-CN.pak']);
    assert.deepEqual(result.removed, ['KO.PAK', 'af.pak', 'fr.pak', 'ja.pak']);
    assert.equal(result.bytesFreed, 4096 + 8192 + 16384 + 512);

    const remaining = (await fs.readdir(localesDir)).sort();
    assert.deepEqual(remaining, ['en-US.pak', 'zh-CN.pak']);
    assert.deepEqual(await fs.readFile(path.join(localesDir, 'zh-CN.pak')), keptFiles['zh-CN.pak']);
    assert.deepEqual(await fs.readFile(path.join(localesDir, 'en-US.pak')), keptFiles['en-US.pak']);
  });

  await withTempDir(async (tmpDir) => {
    const localesDir = path.join(tmpDir, 'locales-case');
    await fs.mkdir(localesDir, { recursive: true });

    await fs.writeFile(path.join(localesDir, 'zh-cn.pak'), Buffer.alloc(300, 1));
    await fs.writeFile(path.join(localesDir, 'EN-US.PAK'), Buffer.alloc(400, 2));
    await fs.writeFile(path.join(localesDir, 'de.pak'), Buffer.alloc(777, 3));

    const result = await pruneLocalesDir(localesDir, DEFAULT_KEEP_LOCALES);

    assert.deepEqual(result.kept, ['EN-US.PAK', 'zh-cn.pak']);
    assert.deepEqual(result.removed, ['de.pak']);
    assert.equal(result.bytesFreed, 777);
  });

  await withTempDir(async (tmpDir) => {
    const localesDir = path.join(tmpDir, 'locales-custom');
    await fs.mkdir(localesDir, { recursive: true });

    await fs.writeFile(path.join(localesDir, 'ja.pak'), Buffer.alloc(128, 1));
    await fs.writeFile(path.join(localesDir, 'zh-CN.pak'), Buffer.alloc(256, 2));

    const result = await pruneLocalesDir(localesDir, new Set(['JA.PAK']));

    assert.deepEqual(result.kept, ['ja.pak']);
    assert.deepEqual(result.removed, ['zh-CN.pak']);
    assert.equal(result.bytesFreed, 256);
  });
});

test('pruneLocalesDir preserves non-.pak files and nested directories', async () => {
  await withTempDir(async (tmpDir) => {
    const localesDir = path.join(tmpDir, 'locales');
    const nestedDir = path.join(localesDir, 'nested');
    const pakNamedDir = path.join(localesDir, 'subdir.pak');
    await fs.mkdir(nestedDir, { recursive: true });
    await fs.mkdir(pakNamedDir, { recursive: true });

    await fs.writeFile(path.join(localesDir, 'zh-CN.pak'), Buffer.alloc(100, 1));
    await fs.writeFile(path.join(localesDir, 'en-US.pak'), Buffer.alloc(200, 2));
    await fs.writeFile(path.join(localesDir, 'fr.pak'), Buffer.alloc(500, 3));
    await fs.writeFile(path.join(localesDir, 'README.txt'), 'keep me', 'utf8');
    await fs.writeFile(path.join(localesDir, 'zh-CN.pak.sha256'), 'abc123', 'utf8');
    await fs.writeFile(path.join(nestedDir, 'ja.pak'), Buffer.alloc(900, 4));
    await fs.writeFile(path.join(pakNamedDir, 'af.pak'), Buffer.alloc(600, 5));

    const result = await pruneLocalesDir(localesDir);

    assert.deepEqual(result.kept, ['en-US.pak', 'zh-CN.pak']);
    assert.deepEqual(result.removed, ['fr.pak']);
    assert.equal(result.bytesFreed, 500);

    const remaining = (await fs.readdir(localesDir)).sort();
    assert.deepEqual(remaining, [
      'README.txt',
      'en-US.pak',
      'nested',
      'subdir.pak',
      'zh-CN.pak',
      'zh-CN.pak.sha256',
    ]);
    assert.equal(await fs.readFile(path.join(localesDir, 'README.txt'), 'utf8'), 'keep me');
    assert.equal(await fs.readFile(path.join(localesDir, 'zh-CN.pak.sha256'), 'utf8'), 'abc123');
    assert.equal((await fs.stat(path.join(nestedDir, 'ja.pak'))).size, 900);
    assert.equal((await fs.stat(path.join(pakNamedDir, 'af.pak'))).size, 600);
  });
});

test('pruneLocalesDir and afterPack handle missing locales directory gracefully', async () => {
  await withTempDir(async (tmpDir) => {
    const missingDir = path.join(tmpDir, 'does-not-exist', 'locales');
    const directResult = await pruneLocalesDir(missingDir);
    assert.deepEqual(directResult, { kept: [], removed: [], bytesFreed: 0 });

    const logged = [];
    const origLog = console.log;
    console.log = (...args) => logged.push(args.join(' '));
    let hookResult;
    try {
      hookResult = await afterPack({ appOutDir: tmpDir });
    } finally {
      console.log = origLog;
    }

    assert.deepEqual(hookResult, { kept: [], removed: [], bytesFreed: 0 });
    assert.equal(logged.length, 1);
    assert.equal(logged[0], '[prune-locales] Kept 0 locale(s), removed 0 locale(s), freed 0.00 MB');
  });
});

test('afterPack({ appOutDir }) runs end-to-end with accurate bytesFreed and concise log output', async () => {
  await withTempDir(async (appOutDir) => {
    const localesDir = path.join(appOutDir, 'locales');
    await fs.mkdir(localesDir, { recursive: true });

    // Sibling Electron runtime file outside locales/ must remain untouched.
    await fs.writeFile(path.join(appOutDir, 'icudtl.dat'), Buffer.alloc(256, 0xaa));

    await fs.writeFile(path.join(localesDir, 'zh-CN.pak'), Buffer.alloc(1024 * 10, 1));
    await fs.writeFile(path.join(localesDir, 'en-US.pak'), Buffer.alloc(1024 * 20, 2));
    const afSize = 1024 * 512; // 0.50 MB
    const frSize = 1024 * 1024; // 1.00 MB
    const jaSize = 1024 * 512; // 0.50 MB
    await fs.writeFile(path.join(localesDir, 'af.pak'), Buffer.alloc(afSize, 3));
    await fs.writeFile(path.join(localesDir, 'fr.pak'), Buffer.alloc(frSize, 4));
    await fs.writeFile(path.join(localesDir, 'ja.pak'), Buffer.alloc(jaSize, 5));

    const logged = [];
    const origLog = console.log;
    console.log = (...args) => logged.push(args.join(' '));
    let result;
    try {
      result = await afterPack({ appOutDir });
    } finally {
      console.log = origLog;
    }

    const expectedBytesFreed = afSize + frSize + jaSize;
    assert.deepEqual(result, {
      kept: ['en-US.pak', 'zh-CN.pak'],
      removed: ['af.pak', 'fr.pak', 'ja.pak'],
      bytesFreed: expectedBytesFreed,
    });
    assert.equal(logged.length, 1);
    assert.equal(
      logged[0],
      '[prune-locales] Kept 2 locale(s), removed 3 locale(s), freed 2.00 MB',
    );

    const remainingLocales = (await fs.readdir(localesDir)).sort();
    assert.deepEqual(remainingLocales, ['en-US.pak', 'zh-CN.pak']);
    assert.equal((await fs.stat(path.join(appOutDir, 'icudtl.dat'))).size, 256);
  });
});

test('desktop/package.json wires afterPack hook cleanly without bundling scripts into asar', async () => {
  const pkg = JSON.parse(await fs.readFile(path.join(desktopRoot, 'package.json'), 'utf8'));

  assert.equal(pkg.build?.afterPack, './scripts/prune-locales.cjs');
  assert.equal(typeof afterPack, 'function');
  assert.equal(typeof afterPack.pruneLocalesDir, 'function');

  const hookPath = path.resolve(desktopRoot, pkg.build.afterPack);
  assert.equal((await fs.stat(hookPath)).isFile(), true);

  const files = pkg.build?.files ?? [];
  assert.ok(Array.isArray(files) && files.length > 0);
  assert.equal(
    files.some((pattern) => String(pattern).includes('scripts')),
    false,
    'build.files must not bundle scripts/ into app.asar',
  );
});
