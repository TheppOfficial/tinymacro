#!/usr/bin/env node
// Source-only consistency checks. This never invokes Gradle, Android tools or a compiler.
// It is NOT a Kotlin/AIDL typecheck, Android resource compiler, or device test.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { createHash } from 'node:crypto';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const errors = [];
const checks = [];
const check = (condition, message) => {
  if (!condition) errors.push(message);
};
const read = relative => fs.readFileSync(path.join(root, relative), 'utf8');
const exists = relative => fs.existsSync(path.join(root, relative));
function walk(relative) {
  if (!exists(relative)) return [];
  return fs.readdirSync(path.join(root, relative), { withFileTypes: true }).flatMap(entry => {
    const child = path.join(relative, entry.name);
    return entry.isDirectory() ? walk(child) : [child];
  });
}

// Small structural XML reader for Android's checked-in XML subset: declarations, comments,
// elements and quoted attributes. Reject DTDs rather than processing external entities.
function xmlElements(text, filename) {
  const stack = [];
  const elements = [];
  let index = 0;
  let roots = 0;
  while (index < text.length) {
    const start = text.indexOf('<', index);
    if (start < 0) break;
    if (text.startsWith('<!--', start)) {
      const end = text.indexOf('-->', start + 4);
      if (end < 0) throw Error('Unclosed XML comment');
      index = end + 3;
      continue;
    }
    if (text.startsWith('<?', start)) {
      const end = text.indexOf('?>', start + 2);
      if (end < 0) throw Error('Unclosed XML declaration');
      index = end + 2;
      continue;
    }
    if (text.startsWith('<![CDATA[', start)) {
      const end = text.indexOf(']]>', start + 9);
      if (end < 0) throw Error('Unclosed CDATA');
      index = end + 3;
      continue;
    }
    if (text.startsWith('<!', start)) throw Error('Unsupported XML declaration/DTD');
    let quote = null;
    let end = start + 1;
    for (; end < text.length; end++) {
      const character = text[end];
      if (quote) {
        if (character === quote) quote = null;
      } else if (character === '"' || character === "'") quote = character;
      else if (character === '>') break;
      else if (character === '<') throw Error('Nested opening bracket in XML tag');
    }
    if (end >= text.length) throw Error('Unclosed XML tag');
    const token = text.slice(start + 1, end).trim();
    if (token.startsWith('/')) {
      const name = token.slice(1).trim();
      if (stack.pop() !== name) throw Error(`Mismatched closing tag ${name}`);
    } else {
      const match = /^([A-Za-z_][\w:.-]*)([\s\S]*?)\/?$/.exec(token);
      if (!match) throw Error(`Invalid XML tag ${token}`);
      const [, name, rest] = match;
      const attributes = {};
      let offset = 0;
      while (offset < rest.length) {
        const whitespace = /^\s+/.exec(rest.slice(offset));
        if (whitespace) offset += whitespace[0].length;
        if (offset === rest.length) break;
        const attribute = /^([A-Za-z_][\w:.-]*)\s*=\s*(["'])([\s\S]*?)\2/.exec(rest.slice(offset));
        if (!attribute) throw Error(`Malformed ${name} attribute near ${rest.slice(offset)}`);
        if (attribute[1] in attributes) throw Error(`Duplicate attribute ${attribute[1]}`);
        attributes[attribute[1]] = attribute[3];
        offset += attribute[0].length;
      }
      if (!stack.length) roots++;
      elements.push({ name, attributes, filename });
      if (!token.endsWith('/')) stack.push(name);
    }
    index = end + 1;
  }
  if (stack.length) throw Error(`Unclosed XML elements ${stack.join(', ')}`);
  if (roots !== 1) throw Error(`Expected one XML root, found ${roots}`);
  return elements;
}

const sources = walk('app/src/main');
const resources = new Set();
const xml = new Map();
for (const filename of sources.filter(name => name.endsWith('.xml'))) {
  try {
    const elements = xmlElements(read(filename), filename);
    xml.set(filename, elements);
    if (filename.startsWith('app/src/main/res/')) {
      const directory = path.basename(path.dirname(filename)).split('-')[0];
      if (directory === 'values') {
        for (const { name, attributes } of elements) {
          if (attributes.name && name !== 'item') resources.add(`${name}/${attributes.name}`);
          else if (name === 'item' && attributes.name && attributes.type) {
            resources.add(`${attributes.type}/${attributes.name}`);
          }
        }
      } else resources.add(`${directory}/${path.basename(filename, '.xml')}`);
    }
  } catch (error) { errors.push(`${filename}: ${error.message}`); }
}
checks.push(`${xml.size} XML files structurally inspected`);
// Android generates Java/Kotlin identifiers with underscores for dotted style names.
const generatedResources = new Set([...resources].map(reference => reference.replaceAll('.', '_')));
for (const filename of sources.filter(name => /\.(kt|xml)$/.test(name))) {
  const text = read(filename);
  const references = filename.endsWith('.kt')
    ? [...text.matchAll(/(?<!android\.)\bR\.(\w+)\.(\w+)/g)].map(match => `${match[1]}/${match[2]}`)
    : [...text.matchAll(/@(?!android:|\+|\{)(\w+)\/([\w.]+)/g)].map(match => `${match[1]}/${match[2]}`);
  for (const reference of references) {
    check((filename.endsWith('.kt') ? generatedResources : resources).has(reference), `${filename}: missing resource @${reference}`);
  }
  check(!text.includes('\u0000'), `${filename}: unexpected NUL byte`);
}
checks.push('Kotlin/XML resource references inspected');

const manifest = xml.get('app/src/main/AndroidManifest.xml') ?? [];
for (const element of manifest.filter(item => ['activity', 'service', 'application'].includes(item.name))) {
  const component = element.attributes['android:name'];
  if (component?.startsWith('.')) {
    const filename = `app/src/main/java/com/thepp/tinymacro/${component.slice(1).replaceAll('.', '/')}.kt`;
    check(exists(filename), `Manifest component has no source: ${component}`);
  }
}
const permissions = new Set(manifest.filter(item => item.name === 'uses-permission').map(item => item.attributes['android:name']));
for (const permission of ['SYSTEM_ALERT_WINDOW', 'FOREGROUND_SERVICE', 'FOREGROUND_SERVICE_SPECIAL_USE', 'POST_NOTIFICATIONS']) {
  check(permissions.has(`android.permission.${permission}`), `Missing manifest permission ${permission}`);
}
check(read('app/build.gradle.kts').includes('applicationId = "com.thepp.tinymacro"'), 'Incorrect application ID');
check(!sources.some(name => name.endsWith('.kt') && /:\s*AccessibilityService\b/.test(read(name))), 'Unexpected AccessibilityService');
checks.push('Manifest components, permission declarations and application ID inspected');

const enginePath = 'app/src/main/java/com/thepp/tinymacro/engine/MacroEngine.kt';
if (exists(enginePath)) {
  const engine = read(enginePath);
  for (const name of ['snapshot', 'scripts', 'selectScript', 'createScript', 'renameScript', 'deleteScript', 'startRecording', 'stopRecording', 'play', 'setPlaybackOptions', 'togglePause', 'stopPlayback', 'stopActive', 'requestShizukuPermission', 'prepareShell', 'releaseShell', 'updateOverlayBounds', 'controlTouchStarted']) {
    check(new RegExp(`\\bfun\\s+${name}\\s*\\(`).test(engine), `Missing UI engine contract method ${name}`);
  }
  for (const name of ['paused', 'elapsedMs', 'maxDurationMs', 'loopTimerMs', 'shellReady']) {
    check(new RegExp(`\\bval\\s+${name}\\s*:`).test(engine), `Missing snapshot field ${name}`);
  }
}
checks.push('UI/engine contract method and field presence inspected (not a typecheck)');

for (const file of ['gradlew', 'gradlew.bat', 'gradle/wrapper/gradle-wrapper.jar', 'gradle/wrapper/gradle-wrapper.properties', 'CONTEXT.txt']) {
  check(exists(file), `Missing project file ${file}`);
}
if (exists('gradle/wrapper/gradle-wrapper.jar')) {
  const hash = createHash('sha256').update(fs.readFileSync(path.join(root, 'gradle/wrapper/gradle-wrapper.jar'))).digest('hex');
  check(hash === '498495120a03b9a6ab5d155f5de3c8f0d986a449153702fb80fc80e134484f17', 'Gradle 8.9 wrapper checksum mismatch');
}
check(/distributionSha256Sum=[a-f0-9]{64}/.test(read('gradle/wrapper/gradle-wrapper.properties')), 'Missing distribution checksum');
const artifacts = walk('app').filter(name => /\.(apk|aab|class|dex)$/.test(name));
check(artifacts.length === 0, `Unexpected app build artifacts: ${artifacts.join(', ')}`);
checks.push('Wrapper integrity and absence of app build artifacts inspected');

for (const line of checks) console.log(`CHECK: ${line}`);
if (errors.length) {
  for (const error of errors) console.error(`FAIL: ${error}`);
  process.exitCode = 1;
} else {
  console.log('PASS: source consistency checks only. No compilation or runtime testing performed.');
}
