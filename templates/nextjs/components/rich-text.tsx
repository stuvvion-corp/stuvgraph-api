/** HTML que escribe el equipo en Studio. No pases aquí texto que venga de los visitantes. */
export function RichText({ html }: { html?: string }) {
    return html ? <div className="rich-text" dangerouslySetInnerHTML={{ __html: html }} /> : null;
}
