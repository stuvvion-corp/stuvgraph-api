<script setup lang="ts">
// La cookie es HttpOnly: solo el servidor sabe si hay vista previa.
const preview = useState('preview', () => import.meta.server && !!useRequestHeaders(['cookie']).cookie?.includes('stuvgraph_preview='));
useHead({ titleTemplate: (title) => (title ? `${title} · Mi sitio` : 'Mi sitio') });
const { stuvgraphSite, stuvgraphUrl } = useRuntimeConfig().public;
if (stuvgraphSite) useHead({ script: [{ src: `${stuvgraphUrl}/public/observability/sdk.js`, defer: true, 'data-site': stuvgraphSite }] });
</script>

<template>
    <p v-if="preview" class="notice">Estás viendo cambios sin publicar. <a href="/api/preview/exit">Salir de la vista previa</a></p>
    <header><nav><NuxtLink to="/">Inicio</NuxtLink></nav></header>
    <main><NuxtPage /></main>
</template>
