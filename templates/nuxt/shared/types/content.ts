export type Block = { __component: string; [field: string]: unknown };
export type Article = { title: string; content?: string; excerpt?: string; image?: string };
export type Page = Article & { sections?: Block[] };
