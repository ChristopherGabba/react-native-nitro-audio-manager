const assert = require('node:assert/strict');
const { Buffer } = require('node:buffer');
const { spawnSync } = require('node:child_process');
const { createRequire } = require('node:module');
const path = require('node:path');
const { test } = require('node:test');

function box(name, payload = Buffer.alloc(0), size = payload.length + 8) {
  const header = Buffer.alloc(8);
  header.writeUInt32BE(size);
  header.write(name, 4);
  return Buffer.concat([header, payload]);
}

function icns(...entries) {
  const payload = Buffer.concat(entries);
  const header = Buffer.alloc(8);
  header.write('icns');
  header.writeUInt32BE(payload.length + 8, 4);
  return Buffer.concat([header, payload]);
}

function iconEntry(name, length = 8) {
  const entry = Buffer.alloc(8);
  entry.write(name);
  entry.writeUInt32BE(length, 4);
  return entry;
}

const jxlHeader = Buffer.concat([
  box('JXL ', Buffer.from([13, 10, 135, 10])),
  box('ftyp', Buffer.from('jxl ')),
]);
const dimensions = Buffer.alloc(12);
dimensions.writeUInt32BE(32, 4);
dimensions.writeUInt32BE(24, 8);
const validHeif = Buffer.concat([
  box('ftyp', Buffer.from('heic')),
  box(
    'meta',
    Buffer.concat([
      Buffer.alloc(4),
      box('iprp', box('ipco', box('ispe', dimensions))),
    ])
  ),
]);

const malformed = {
  'ICNS first entry': icns(iconEntry('icp4', 0)),
  'ICNS later entry': icns(iconEntry('icp4'), iconEntry('icp5', 0)),
  'JXL partial stream': Buffer.concat([
    jxlHeader,
    box('jxlp', Buffer.alloc(0), 0),
  ]),
  'HEIF file type': box('ftyp', Buffer.from('heic'), 0),
  'HEIF nested box': Buffer.concat([
    box('ftyp', Buffer.from('heic')),
    box('meta', Buffer.alloc(0), 0),
  ]),
};

for (const workspace of ['.', 'example']) {
  const workspaceRequire = createRequire(
    path.resolve(__dirname, '..', workspace, 'package.json')
  );
  const metroRequire = createRequire(
    workspaceRequire.resolve('metro/package.json')
  );
  let imageSizePath;
  try {
    imageSizePath = metroRequire.resolve('image-size');
  } catch {
    // Metro 0.87+ no longer depends on image-size.
    continue;
  }

  for (const [name, input] of Object.entries(malformed)) {
    test(`${workspace}: rejects malformed ${name} without hanging`, () => {
      // Run the real Metro dependency in a subprocess so a regression cannot hang CI.
      const result = spawnSync(
        process.execPath,
        [
          '-e',
          `
        const assert = require('node:assert/strict');
        const size = require(${JSON.stringify(imageSizePath)});
        assert.throws(() => size(Buffer.from(${JSON.stringify(input.toString('base64'))}, 'base64')), TypeError);
      `,
        ],
        { timeout: 3000, encoding: 'utf8' }
      );
      assert.ifError(result.error);
      assert.equal(result.status, 0, result.stderr);
    });
  }

  test(`${workspace}: still reads valid ICNS, HEIF, and PNG dimensions`, () => {
    const size = require(imageSizePath);
    const icon = size(icns(iconEntry('icp4'), iconEntry('icp5')));
    assert.equal(icon.width, 16);
    assert.equal(icon.images[1].width, 32);
    assert.deepEqual(size(validHeif), { width: 32, height: 24, type: 'heic' });
    const png = Buffer.from(
      'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+afooAAAAASUVORK5CYII=',
      'base64'
    );
    assert.deepEqual(size(png), { width: 1, height: 1, type: 'png' });
  });
}

test('Xcode dependency loads cleanly and retains UUID v4 API if present', () => {
  const exampleRequire = createRequire(
    path.resolve(__dirname, '../example/package.json')
  );
  const xcodePath = exampleRequire.resolve('xcode');
  assert.ok(xcodePath);
  const xcodeRequire = createRequire(xcodePath);
  let uuid;
  try {
    uuid = xcodeRequire('uuid');
  } catch {
    // Newer xcode versions no longer depend on uuid.
    return;
  }
  const first = uuid.v4();
  assert.equal(uuid.validate(first), true);
  assert.equal(uuid.version(first), 4);
  assert.notEqual(uuid.v4(), first);
});
