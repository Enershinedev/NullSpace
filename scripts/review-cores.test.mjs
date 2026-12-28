import test from 'node:test'
import assert from 'node:assert/strict'
import { sources, latest, critical } from './review-cores.mjs'

function release(s, n) {
  const tag = s.prefix + n
  return {
    id: 1, url: `https://api.github.com/repos/${s.repo}/releases/1`,
    tag_name: tag, draft: false, prerelease: false,
    assets: [{
      state: 'uploaded', size: 10, name: s.asset, digest: 'sha256:' + 'a'.repeat(64),
      browser_download_url: `https://github.com/${s.repo}/releases/download/${tag}/${s.asset}`,
    }],
  }
}

for (const s of sources) {
  test(s.repo + ' strictly selects stable tags', () => {
    const r = n => release(s, n)
    const good = r('30.10.2')
    const list = [r('30.9.9'), r('34.0.1-RC1'), r('nightly'), r('33.0.0-beta'),
      { ...r('36.0.0'), prerelease: true }, { ...r('35.0.0'), draft: true }, good]
    assert.equal(latest(s, list).tag, good.tag_name)
    assert.equal(latest(s, list).status, s.previous ? 'new' : 'compare-commit')
    if (s.previous) assert.equal(latest(s, [r(s.previous), r('0.0.1')]).status, 'no-upgrade')
    assert.throws(() => latest(s, [{ ...good, url: 'https://example.org' }]))
    assert.throws(() => latest(s, [{ ...good, tag_name: 'dev-30.10.2' }]))
    if (s.asset) {
      for (const field of ['digest', 'browser_download_url', 'name', 'state']) {
        const bad = r('31.1.1')
        bad.assets[0][field] = 'invalid'
        assert.throws(() => latest(s, [bad, good]))
      }
    }
  })
}

test('warnings only include published high or critical advisory IDs', () => {
  const a = { state: 'published', severity: 'critical', ghsa_id: 'GHSA-aaaa-bbbb-cccc' }
  assert.deepEqual(critical([a, { ...a, severity: 'low' }, { ...a, withdrawn_at: 'date' },
    { ...a, ghsa_id: '::warning::' }]), [a.ghsa_id])
})
