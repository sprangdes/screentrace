/**
 * The preview as it stood when the page sent a request (ADR 0197). Another answer to that request
 * starts from here, not from what the first answer left behind. The nodes themselves are kept, so a
 * page plan's references stay valid, also when the page is shown again in a new frame.
 */
export interface PageMoment {
  restore(): void;
  /** Shows this moment in a fresh frame of the same screen. */
  place(doc: Document): void;
}

/** Marks the viewer keeps on the preview: they follow the review, not the page's own history. */
const OWN =
  /^data-(?:review-status|original-outline|spotlight|line-trigger|simulation-capable|st-role-hidden|st-alternative-off|st-viewer-trust)$/;

export function pageMoment(doc: Document): PageMoment {
  const body = doc.body,
    nodes: Node[] = [body],
    walker = doc.createTreeWalker(body);
  while (walker.nextNode()) nodes.push(walker.currentNode);
  const children = nodes.map((n) => Array.from(n.childNodes)),
    text = nodes.map((n) => (n.nodeType === 1 ? undefined : n.nodeValue)),
    attributes = nodes.map((n) =>
      n.nodeType === 1
        ? new Map(
            Array.from((n as Element).attributes, (a) => [a.name, a.value] as [string, string]),
          )
        : undefined,
    ),
    fields = nodes.map((n) => {
      const field = n as HTMLInputElement;
      if (field.localName === 'option') return (n as HTMLOptionElement).selected;
      return ['input', 'textarea'].includes(field.localName) && field.type !== 'file'
        ? { value: field.value, checked: field.checked }
        : undefined;
    });
  const restore = () => {
    const moved = nodes
      .map((node, i) => ({ node: node as Element, kept: children[i] }))
      .filter(
        ({ node, kept }) =>
          node.childNodes.length !== kept.length || kept.some((c, i) => node.childNodes[i] !== c),
      );
    // Emptied first: a part that moved into another one can always move back.
    for (const { node } of moved) node.replaceChildren();
    for (const { node, kept } of moved) node.append(...(kept as Element[]));
    nodes.forEach((node, i) => {
      const known = attributes[i];
      if (!known) {
        if (node.nodeValue !== text[i]) node.nodeValue = text[i]!;
        return;
      }
      const element = node as Element;
      for (const { name } of Array.from(element.attributes))
        if (!known.has(name) && !OWN.test(name)) element.removeAttribute(name);
      for (const [name, value] of known)
        if (!OWN.test(name) && element.getAttribute(name) !== value)
          element.setAttribute(name, value);
    });
    // After the attributes: some of them also set a field's value.
    nodes.forEach((node, i) => {
      const field = fields[i];
      if (typeof field === 'boolean') (node as HTMLOptionElement).selected = field;
      else if (field) {
        (node as HTMLInputElement).value = field.value;
        if (node.nodeName === 'INPUT') (node as HTMLInputElement).checked = field.checked;
      }
    });
  };
  return {
    restore,
    place: (fresh) => {
      // Moved first: a browser ignores styles written in a document that is no longer shown.
      if (fresh !== body.ownerDocument) fresh.body.replaceWith(fresh.adoptNode(body));
      restore();
    },
  };
}
