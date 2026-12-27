// SPDX-License-Identifier: GPL-3.0-only
'use strict';

const fs = require('node:fs');
const path = require('node:path');

const fsp = fs.promises;

const DEFAULT_KEEP_LOCALES = new Set(['zh-cn.pak', 'en-us.pak']);

/**
 * Normalize an iterable of locale filenames to a lowercase Set.
 * @param {Iterable<string> | undefined} keepSet
 * @returns {Set<string>}
 */
function normalizeKeepSet(keepSet) {
  const source = keepSet ?? DEFAULT_KEEP_LOCALES;
  return new Set(Array.from(source, (name) => String(name).toLowerCase()));
}

/**
 * Remove unneeded Chromium/Electron *.pak locale files inside `localesDir`.
 * Only top-level regular `*.pak` files not present in `keepSet` (matched
 * case-insensitively) are deleted; non-`.pak` files and subdirectories are
 * preserved untouched. Missing directories are handled gracefully.
 *
 * @param {string} localesDir
 * @param {Iterable<string>} [keepSet=DEFAULT_KEEP_LOCALES]
 * @returns {Promise<{ kept: string[], removed: string[], bytesFreed: number }>}
 */
async function pruneLocalesDir(localesDir, keepSet = DEFAULT_KEEP_LOCALES) {
  const kept = [];
  const removed = [];
  let bytesFreed = 0;

  let entries;
  try {
    entries = await fsp.readdir(localesDir, { withFileTypes: true });
  } catch (err) {
    if (err && (err.code === 'ENOENT' || err.code === 'ENOTDIR')) {
      return { kept, removed, bytesFreed };
    }
    throw err;
  }

  const normalizedKeep = normalizeKeepSet(keepSet);

  for (const entry of entries) {
    if (!entry.isFile()) {
      continue;
    }

    const lowerName = entry.name.toLowerCase();
    if (!lowerName.endsWith('.pak')) {
      continue;
    }

    if (normalizedKeep.has(lowerName)) {
      kept.push(entry.name);
      continue;
    }

    const fullPath = path.join(localesDir, entry.name);
    const stat = await fsp.stat(fullPath);
    await fsp.unlink(fullPath);
    removed.push(entry.name);
    bytesFreed += stat.size;
  }

  kept.sort();
  removed.sort();
  return { kept, removed, bytesFreed };
}

/**
 * electron-builder `afterPack` hook: prune unused Electron locale `.pak` files
 * inside `<appOutDir>/locales` while preserving `zh-CN.pak` and `en-US.pak`.
 *
 * @param {{ appOutDir?: string }} context
 * @returns {Promise<{ kept: string[], removed: string[], bytesFreed: number }>}
 */
module.exports = async function afterPack(context) {
  if (!context || typeof context.appOutDir !== 'string' || !context.appOutDir) {
    return { kept: [], removed: [], bytesFreed: 0 };
  }

  const localesDir = path.join(context.appOutDir, 'locales');
  const result = await pruneLocalesDir(localesDir, DEFAULT_KEEP_LOCALES);
  const freedMb = (result.bytesFreed / (1024 * 1024)).toFixed(2);

  console.log(
    `[prune-locales] Kept ${result.kept.length} locale(s), removed ${result.removed.length} locale(s), freed ${freedMb} MB`,
  );

  return result;
};

module.exports.afterPack = module.exports;
module.exports.pruneLocalesDir = pruneLocalesDir;
module.exports.DEFAULT_KEEP_LOCALES = DEFAULT_KEEP_LOCALES;
