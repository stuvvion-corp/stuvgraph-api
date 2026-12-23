import type { Metadata } from 'next';
import { draftMode } from 'next/headers';
import Link from 'next/link';
import Script from 'next/script';
import type { ReactNode } from 'react';
import './globals.css';

export const metadata: Metadata = {
    metadataBase: new URL(process.env.SITE_URL ?? 'http://localhost:3000'),
    title: { default: 'Mi sitio', template: '%s · Mi sitio' },
};

export default async function RootLayout({ children }: { children: ReactNode }) {
    const site = process.env.NEXT_PUBLIC_STUVGRAPH_SITE;
    const { isEnabled } = await draftMode();
    return (
        <html lang="es">
            <body>
                {isEnabled && <p className="notice">Estás viendo cambios sin publicar. <a href="/api/preview/exit">Salir de la vista previa</a></p>}
                <header><nav><Link href="/">Inicio</Link></nav></header>
                <main>{children}</main>
                {site && <Script src={`${process.env.NEXT_PUBLIC_STUVGRAPH_URL}/public/observability/sdk.js`} data-site={site} strategy="afterInteractive" />}
            </body>
        </html>
    );
}
