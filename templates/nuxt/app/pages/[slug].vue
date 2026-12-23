<script setup lang="ts">
const slug = String(useRoute().params.slug);
const page = await useEntry('page', slug, `/${slug}`);
</script>

<template>
    <div>
        <ArticleBody :values="page.data.attributes.values" :experiment="page.meta?.experiment" />
        <CmsSections :blocks="page.data.attributes.values.sections" />
    </div>
</template>
