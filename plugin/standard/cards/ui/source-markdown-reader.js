import { mountHtml } from '../../components/html/index.js';

export default {
  id: 'source-markdown', label: '阅读版', formats: ['markdown'], priority: 10,
  available: () => Boolean(window.ReductionMarkdown && window.marked && window.DOMPurify),
  mount: (target, source) => mountHtml(target, source.text.replace(/^\uFEFF/, ''), undefined, '', {markdown:true}),
};
