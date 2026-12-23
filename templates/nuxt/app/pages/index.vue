<script setup lang="ts">
const { data } = await useFetch('/api/posts');
</script>

<template>
    <div>
        <h1>Publicaciones</h1>
        <p v-if="!data?.data.length">Todavía no hay nada publicado.</p>
        <ul class="posts">
            <li v-for="{ id, attributes: { slug, values } } in data?.data" :key="id">
                <NuxtLink :to="`/blog/${slug}`"><CmsImage :src="values.image" alt="" /><h2>{{ values.title }}</h2></NuxtLink>
                <p v-if="values.excerpt">{{ values.excerpt }}</p>
            </li>
        </ul>
    </div>
</template>
