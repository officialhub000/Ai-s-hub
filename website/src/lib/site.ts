// Links and facts used across the site. Change them here.
export const site = {
  name: 'Ai’sHub',
  tagline: 'Every AI agent, in your pocket.',
  repo: 'https://github.com/officialhub000/Ai-s-hub',
  releases: 'https://github.com/officialhub000/Ai-s-hub/releases',
  latest: 'https://github.com/officialhub000/Ai-s-hub/releases/latest',
  issues: 'https://github.com/officialhub000/Ai-s-hub/issues',
  discord: 'https://discord.gg/pJvvTDTc6G',
  whatsapp: 'https://chat.whatsapp.com/IGQX8q9zSVV0RarG70sclV',
  vscode: 'https://github.com/officialhub000/Ai-s-hub/tree/arena/21c3c965-ai-s-hub/vscode-extension',
  pluginSdk: 'https://github.com/officialhub000/Ai-s-hub/tree/arena/21c3c965-ai-s-hub/extension_docs',
  video: 'https://github.com/user-attachments/assets/821731b9-9713-4988-b358-09dc62aef006',
  /** This website's own repository. */
  websiteRepo: 'https://github.com/officialhub000/Ai-s-hub/tree/arena/21c3c965-ai-s-hub/website',
  /** "Edit this page" links: this + the page's path inside src/content/docs. */
  editDocs: 'https://github.com/officialhub000/Ai-s-hub/edit/arena/21c3c965-ai-s-hub/website/src/content/docs/',
  /** The app's version and changelog, read in the browser for the "New version" badge. */
  versionJson: 'https://raw.githubusercontent.com/officialhub000/Ai-s-hub/refs/heads/arena/21c3c965-ai-s-hub/version.json',
  minAndroid: 'Android 7.0+',
  license: 'GPLv3',
}

/** URL of a file in public/, with the site's base path in front. */
export const asset = (path: string) => import.meta.env.BASE_URL + path.replace(/^\//, '')

/** The base path without the trailing slash, like `/aishub` ('' at the domain root). */
export const BASE = import.meta.env.BASE_URL.replace(/\/$/, '')
/** The router's location.pathname includes the base; this gives the path inside the site, like `/docs`. */
export const stripBase = (path: string) => (BASE && path.startsWith(BASE) ? path.slice(BASE.length) || '/' : path)
