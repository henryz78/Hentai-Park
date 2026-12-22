// Window shortcuts must never page a covered or retained reader.
export function acceptsReaderKey(event: KeyboardEvent, root: HTMLElement | null) {
  return (
    !event.defaultPrevented &&
    !event.isComposing &&
    !document.hidden &&
    !event.altKey &&
    !event.metaKey &&
    !event.ctrlKey &&
    !event.shiftKey &&
    !!root &&
    !root.closest('[hidden],[inert],[aria-hidden="true"]') &&
    !document.querySelector(
      'dialog[open],details.reader-tools[open],[aria-modal="true"]:not([hidden]),.media-settings:not([hidden])',
    ) &&
    !(
      event.target instanceof Element &&
      event.target.closest(
        'input,textarea,select,button,a,[contenteditable],dialog,[role="slider"],[role="menu"],video,audio,.media-surface',
      )
    )
  );
}
