// plist before 5.0.1 has a high-severity advisory (GHSA-rwwr-mcmf-whxp), and plist 5 dropped the
// default export that @electron/packager, osx-sign and universal import. This adapter gives them
// plist 5 with that export; remove it once those packages accept a fixed plist themselves.
import * as plist from 'plist-upstream';

export * from 'plist-upstream';
export default plist;
