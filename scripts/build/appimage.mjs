// AppImageUpdate metadata always follows the public download repository, even
// when the build runs in the internal source repository.
import { createHash } from 'node:crypto';
import { copyFileSync, readFileSync, writeFileSync } from 'node:fs';
import { basename, join } from 'node:path';

const REPOSITORY = 'debug2048/Harnex';
const ARCHITECTURES = { 'linux-x64': 'x86_64', 'linux-arm64': 'aarch64', 'linux-armhf': 'armhf' };

export function appImageName(version, target) {
  if (!/^\d+\.\d+\.\d+(?:-[A-Za-z0-9.-]+)?$/.test(version) || !ARCHITECTURES[target]) {
    throw new Error(`Invalid AppImage version/target: ${version}/${target}`);
  }
  return `Harnex-${version}-${ARCHITECTURES[target]}.AppImage`;
}

export function appImageUpdateInformation(version, target) {
  appImageName(version, target);
  const channel = version.includes('-') ? 'latest-pre' : 'latest';
  return `gh-releases-zsync|${REPOSITORY.replace('/', '|')}|${channel}|Harnex-*-${ARCHITECTURES[target]}.AppImage.zsync`;
}

export function appImageDownloadUrl(version, target) {
  return `https://github.com/${REPOSITORY}/releases/download/v${version}/${appImageName(version, target)}`;
}

function readZsync(file) {
  const bytes = readFileSync(file);
  const lf = bytes.indexOf('\n\n'), crlf = bytes.indexOf('\r\n\r\n');
  const separator = crlf >= 0 && (lf < 0 || crlf < lf) ? '\r\n\r\n' : '\n\n';
  const end = bytes.indexOf(separator);
  if (end < 0 || end + separator.length >= bytes.length) throw new Error(`Invalid zsync file: ${file}`);
  const lines = bytes.subarray(0, end).toString('utf8').split(/\r?\n/);
  if (!lines[0].startsWith('zsync: ')) throw new Error(`Invalid zsync header: ${file}`);
  const field = name => {
    const matches = lines.filter(line => line.startsWith(`${name}: `));
    if (matches.length !== 1) throw new Error(`Expected one zsync ${name}: ${file}`);
    return matches[0].slice(name.length + 2);
  };
  return { lines, field, blocks: bytes.subarray(end + separator.length) };
}

// Check the pair before copying it or accepting it into a release inventory.
export function verifyAppImageZsync(appimage, expectedUrl) {
  const zsync = readZsync(`${appimage}.zsync`);
  const bytes = readFileSync(appimage);
  if (zsync.field('Filename') !== basename(appimage)
    || zsync.field('Length') !== String(bytes.length)
    || zsync.field('SHA-1').toLowerCase() !== createHash('sha1').update(bytes).digest('hex')) {
    throw new Error(`AppImage/zsync mismatch: ${basename(appimage)}`);
  }
  if (expectedUrl && zsync.field('URL') !== expectedUrl) {
    throw new Error(`AppImage zsync URL mismatch: ${basename(appimage)}`);
  }
  return zsync;
}

export function copyAppImageWithUpdate(source, directory, version, target) {
  const zsync = verifyAppImageZsync(source);
  const name = appImageName(version, target);
  const destination = join(directory, name);
  // Tauri chooses its own bundle filename. Only the text headers change when
  // collecting the public pair; the AppImage and binary block checksums stay intact.
  const lines = zsync.lines.filter(line => !line.startsWith('Filename: ') && !line.startsWith('URL: '));
  lines.push(`Filename: ${name}`, `URL: ${appImageDownloadUrl(version, target)}`);
  copyFileSync(source, destination);
  writeFileSync(`${destination}.zsync`, Buffer.concat([Buffer.from(lines.join('\n') + '\n\n'), zsync.blocks]));
}
