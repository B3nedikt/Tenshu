/**
 * Whether [folderPath] is, sits inside, or contains the camera backup (`shared-realm-lifecycle.md` §3.5): a shared
 * folder stays live, so photos backed up into it later reach the people it is shared with, and the share screen says so.
 */
export function holdsBackups(folderPath: string): boolean {
  return folderPath === '/' || folderPath === '/Backup' || folderPath.startsWith('/Backup/')
}
