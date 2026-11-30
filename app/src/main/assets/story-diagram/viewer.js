(() => {
    const target = document.getElementById('diagram');

    // Ignore per-diagram configuration and external interactions. The offline viewer owns its settings.
    function flowchartSource(input) {
        const source = input.trim()
            .replace(/^---\r?\n[\s\S]*?\r?\n---(?:\r?\n|$)/, '')
            .replace(/%%\{[\s\S]*?\}%%/g, '')
            .trim();
        const firstLine = source.split(/\r?\n/).find(line => line.trim() && !line.trim().startsWith('%%'));
        if (source.length > 20000 || !/^\s*(?:flowchart|graph)\b/.test(firstLine ?? '')) {
            throw new Error('Expected Mermaid flowchart syntax');
        }
        return source;
    }

    window.storyRenderDiagram = async (input, expanded) => {
        document.documentElement.classList.toggle('expanded', expanded);
        try {
            const mermaid = window.mermaid;
            if (!mermaid) throw new Error('Mermaid unavailable');
            mermaid.initialize({
                startOnLoad: false,
                securityLevel: 'strict',
                suppressErrorRendering: true,
                htmlLabels: false,
                maxTextSize: 20000,
                maxEdges: 240,
                theme: 'base',
                fontFamily: 'system-ui, sans-serif',
                flowchart: {useMaxWidth: false, curve: 'linear'},
                themeVariables: {
                    primaryColor: '#f9d4e7',
                    primaryTextColor: '#482338',
                    primaryBorderColor: '#aa5b83',
                    lineColor: '#885471',
                    secondaryColor: '#f8e4f2',
                    tertiaryColor: '#fff5fa',
                    edgeLabelBackground: '#fff8fc'
                }
            });
            const {svg} = await mermaid.render('storyFlow', flowchartSource(input));
            const root = new DOMParser().parseFromString(svg, 'image/svg+xml').documentElement;
            if (root.localName !== 'svg') throw new Error('Missing rendered flowchart');
            root.querySelectorAll('a').forEach(link => link.replaceWith(...link.childNodes));
            root.removeAttribute('width');
            root.removeAttribute('height');
            root.style.removeProperty('max-width');
            target.classList.remove('failed');
            target.replaceChildren(root);
            target.dataset.rendered = 'true';
        } catch (_) {
            const message = document.createElement('p');
            message.id = 'status';
            message.textContent = '流程图暂时无法绘制。以下是原始 Mermaid 内容。';
            const source = document.createElement('pre');
            source.textContent = input;
            target.classList.add('failed');
            target.replaceChildren(message, source);
            target.dataset.rendered = 'false';
        }
    };
})();
