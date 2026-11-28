import React from 'react';
import Link from '@docusaurus/Link';
import {useAnchorTargetClassName} from '@docusaurus/theme-common';

// These links cross locale roots; the active locale's /en base must not be added again.
export default function DocumentationLink({href,autoAddBaseUrl=true,target,...props}) {
  const crossesLocale=typeof href==='string'&&href.startsWith('locale://');
  const anchorClass=useAnchorTargetClassName(props.id);
  return <Link {...props} href={crossesLocale?href.replace('locale://','pathname://'):href}
    target={crossesLocale?'_self':target} className={[anchorClass,props.className].filter(Boolean).join(' ')}
    autoAddBaseUrl={crossesLocale?false:autoAddBaseUrl}/>;
}
