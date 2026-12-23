import { notFound } from 'next/navigation';
import { ArticleBody } from '@/components/experiment';
import { Sections } from '@/components/sections';
import { metadataOf } from '@/lib/metadata';
import { allSlugs, getEntry, type Page } from '@/lib/stuvgraph';

type Props = { params: Promise<{ slug: string }> };

export const generateStaticParams = () => allSlugs('page');

export async function generateMetadata({ params }: Props) {
    const { slug } = await params;
    return metadataOf(await getEntry<Page>('page', slug), `/${slug}`);
}

export default async function CmsPage({ params }: Props) {
    const { slug } = await params;
    const page = await getEntry<Page>('page', slug);
    if (!page) notFound();
    const { sections, ...values } = page.data.attributes.values;
    return (
        <>
            <ArticleBody values={values} experiment={page.meta?.experiment} />
            <Sections blocks={sections} />
        </>
    );
}
