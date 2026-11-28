export default {
  title: '开发者文档',
  url: 'http://localhost',
  baseUrl: '/',
  staticDirectories: ['build/static'],
  clientModules: ['./diagram-anchors.mjs'],
  onBrokenLinks: 'throw',
  onBrokenAnchors: 'throw',
  i18n: {
    defaultLocale: 'zh-Hans',
    locales: ['zh-Hans', 'en'],
    path: 'build/i18n',
    localeConfigs: {
      'zh-Hans': {label: '中文', htmlLang: 'zh-Hans'},
      en: {label: 'English', htmlLang: 'en'},
    },
  },
  markdown: {
    format: 'md',
    mermaid: true,
    hooks: {onBrokenMarkdownLinks: 'throw'},
  },
  themes: ['@docusaurus/theme-mermaid'],
  presets: [
    ['classic', {
      docs: {
        path: 'build/content',
        routeBasePath: '/',
        sidebarPath: './sidebars.mjs',
      },
      blog: false,
      pages: false,
      theme: {customCss: './theme.css'},
    }],
  ],
  themeConfig: {
    navbar: {
      title: 'Reduction 开发者文档',
      items: [
        {to: '/plugin/', label: '插件协议', position: 'left'},
        {type: 'localeDropdown', position: 'right'},
        {href: 'https://github.com/mindtravel/Reduction', label: 'GitHub', position: 'right'},
      ],
    },
    docs: {sidebar: {hideable: true}},
    mermaid: {
      theme: {light: 'neutral', dark: 'dark'},
      options: {
        flowchart: {htmlLabels: false, useMaxWidth: false},
        state: {useMaxWidth: false},
      },
    },
  },
};
