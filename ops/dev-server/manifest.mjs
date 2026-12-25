import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';

// The `dev-latest` release manifest is written by .github/scripts/release-metadata.mjs.
// The agent trusts nothing in it until it has been through parseManifest: the commit
// is used as a directory name and a git ref, and the jar names as file names.

const SHA = /^[0-9a-f]{40}$/;
const SHA256 = /^[0-9a-f]{64}$/;
// <year>.<month>.<run>.<attempt>[-dev]-g<12 hex>, as releaseVersion() builds it.
const VERSION = /^\d{4}\.\d{1,2}\.\d+\.\d+(-dev)?-g[0-9a-f]{12}$/;
// A plain file name, also safe as a `gh release download -p` glob.
const JAR = /^[A-Za-z0-9][A-Za-z0-9._-]*\.jar$/;

/** Validates a parsed manifest and returns only the fields the agent uses. Throws on anything else. */
export function parseManifest(value) {
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error('Manifest is not an object');
  const { sha, version, jars, sha256 } = value;
  if (typeof sha !== 'string' || !SHA.test(sha)) throw new Error('Manifest sha is not a 40-character lower-case hex commit');
  if (typeof version !== 'string' || !VERSION.test(version)) throw new Error('Manifest version has an unexpected format');
  if (!Array.isArray(jars) || jars.length === 0 || new Set(jars).size !== jars.length) throw new Error('Manifest jars must be a non-empty list without duplicates');
  for (const jar of jars) {
    if (typeof jar !== 'string' || path.basename(jar) !== jar || !JAR.test(jar)) throw new Error('Manifest jar name is not a plain .jar file name');
  }
  if (!sha256 || typeof sha256 !== 'object' || Array.isArray(sha256)) throw new Error('Manifest has no sha256 map');
  if ([...Object.keys(sha256)].sort().join('\n') !== [...jars].sort().join('\n')) throw new Error('Manifest sha256 map does not match its jars');
  for (const jar of jars) {
    if (typeof sha256[jar] !== 'string' || !SHA256.test(sha256[jar])) throw new Error('Manifest sha256 entry is not a hex digest');
  }
  return { sha, version, jars: [...jars], sha256: { ...sha256 } };
}

/** The same build twice: what the poll saw and what the download delivered. */
export function sameBuild(a, b) {
  return a.sha === b.sha && a.version === b.version && JSON.stringify([...a.jars].sort()) === JSON.stringify([...b.jars].sort())
    && a.jars.every((jar) => a.sha256[jar] === b.sha256[jar]);
}

/** Throws unless every jar in `directory` is a regular file whose SHA-256 is the manifest's. */
export function verifyDownloadedJars(manifest, directory) {
  for (const jar of manifest.jars) {
    const file = path.join(directory, jar);
    if (!fs.existsSync(file) || !fs.lstatSync(file).isFile()) throw new Error(`Downloaded jar ${jar} is missing or not a regular file`);
    const digest = crypto.createHash('sha256').update(fs.readFileSync(file)).digest('hex');
    if (digest !== manifest.sha256[jar]) throw new Error(`Downloaded jar ${jar} does not match the manifest hash`);
  }
}
