<script setup lang="ts">
const slug = String(useRoute().params.slug);
const post = await useEntry('post', slug, `/blog/${slug}`);
</script>

<template>
    <article>
        <ArticleBody :values="post.data.attributes.values" :experiment="post.meta?.experiment" />
    </article>
</template>
