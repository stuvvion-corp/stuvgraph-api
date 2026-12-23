export default defineNuxtConfig({
    compatibilityDate: '2026-12-01',
    css: ['~/assets/main.css'],
    app: { head: { htmlAttrs: { lang: 'es' } } },
    // Cada valor se cambia al desplegar con su variable NUXT_… (ver .env.example), sin volver a compilar.
    runtimeConfig: {
        stuvgraph: { projectId: '', url: 'https://cms.stuvvion.com/v2', apiKey: '' },
        stuvcommerce: { storeKey: '', url: 'https://shop.stuvvion.com' },
        siteUrl: 'http://localhost:3000',
        public: { stuvgraphSite: '', stuvgraphUrl: 'https://cms.stuvvion.com/v2' },
    },
});
