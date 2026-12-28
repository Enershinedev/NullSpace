// Node 22+, no dependencies, no artifact downloads. Run explicitly with --check.
import { pathToFileURL } from 'node:url'

export const sources = [
  { repo: 'XTLS/libXray', prefix: 'v', previous: '26.11.9', asset: 'libxray-android.zip' },
  { repo: 'XTLS/Xray-core', prefix: 'v', previous: null }, // pinned by Go pseudo-version, not a release tag
  { repo: 'HyNetworks/hysteria', prefix: 'app/v', previous: '2.14.1', asset: 'hysteria-android-arm64' },
  { repo: 'heiher/hev-socks5-tunnel', prefix: '', previous: '2.21.0', asset: 'hev-socks5-tunnel.aar' },
]

const version = /^(0|[1-9]\d{0,5})\.(0|[1-9]\d{0,5})\.(0|[1-9]\d{0,5})$/
const sha = /^sha256:[a-f0-9]{64}$/

function compare(a, b) {
  const x = a.split('.').map(Number)
  const y = b.split('.').map(Number)
  return x[0] - y[0] || x[1] - y[1] || x[2] - y[2]
}

export function latest(source, releases) {
  const candidates = []
  for (const r of releases) {
    if (r.draft !== false || r.prerelease !== false || typeof r.tag_name !== 'string') continue
    const tag = r.tag_name
    if (!tag.startsWith(source.prefix)) continue
    const number = tag.slice(source.prefix.length)
    if (!version.test(number)) continue
    if (!Number.isSafeInteger(r.id) || r.url !== `https://api.github.com/repos/${source.repo}/releases/${r.id}`) continue
    candidates.push({ number, tag, assets: r.assets })
  }
  candidates.sort((a, b) => compare(b.number, a.number))
  const result = candidates[0]
  if (!result) throw new Error('No matching stable release')
  const { tag, number, assets } = result
  const status = !source.previous ? 'compare-commit' : compare(number, source.previous) > 0 ? 'new' : 'no-upgrade'
  if (!source.asset) return { tag, status }
  const exact = assets.filter(a => a.name === source.asset)
  const asset = exact[0]
  const origin = `https://github.com/${source.repo}/releases/download/`
  const urls = [tag, encodeURIComponent(tag)].map(t => origin + t + '/' + source.asset)
  if (exact.length !== 1 || asset.state !== 'uploaded' || !(asset.size > 0) ||
      !urls.includes(asset.browser_download_url) || !sha.test(asset.digest)) throw new Error('Unverified asset')
  return { tag, status, digest: asset.digest }
}

async function metadata(repo, endpoint) {
  const response = await fetch('https://api.github.com/repos/' + repo + '/' + endpoint, {
    redirect: 'error', signal: AbortSignal.timeout(15000),
    headers: { Accept: 'application/vnd.github+json', 'User-Agent': 'NullSpace-release-review' },
  })
  if (!response.ok) throw new Error('Metadata unavailable')
  const chunks = []
  let bytes = 0
  for await (const chunk of response.body) {
    bytes += chunk.length
    if (bytes > 4 * 1024 * 1024) throw new Error('Response too large')
    chunks.push(chunk)
  }
  return JSON.parse(Buffer.concat(chunks).toString('utf8'))
}

export function critical(advisories) {
  return advisories.filter(a => a.state === 'published' && !a.withdrawn_at &&
    ['critical', 'high'].includes(a.severity) && /^GHSA-[a-z0-9]{4}(-[a-z0-9]{4}){2}$/.test(a.ghsa_id))
    .map(a => a.ghsa_id)
}

async function review(source) {
  const { repo } = source
  try {
    const advisories = critical(await metadata(repo, 'security-advisories?per_page=100'))
    if (advisories.length) {
      console.log(repo, 'Review advisories:', advisories.join(' '))
      process.exitCode = 1
    }
  } catch {
    console.error(repo, 'Advisory coverage unknown')
    process.exitCode = 1
  }
  try {
    const result = latest(source, await metadata(repo, 'releases?per_page=30'))
    const commit = await metadata(repo, 'commits/' + encodeURIComponent(result.tag))
    if (!/^[a-f0-9]{40}$/.test(commit.sha)) throw new Error('Invalid revision')
    const verified = commit.commit?.verification?.verified === true
    console.log(repo, result.status, result.tag, commit.sha, result.digest ?? 'source-only',
      verified ? 'GitHub-verified-commit' : 'signature-unconfirmed')
    if (!verified || result.status === 'new') process.exitCode = 1
  } catch {
    console.error(repo, 'Cannot validate release metadata')
    process.exitCode = 1
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  if (process.argv[2] !== '--check') throw new Error('Explicit --check required')
  for (const source of sources) await review(source)
}
