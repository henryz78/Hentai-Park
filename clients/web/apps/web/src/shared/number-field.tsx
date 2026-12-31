import { useEffect, useId, useState } from 'react';

type NumberFieldProps = {
  label: string;
  value: number;
  min: number;
  max: number;
  step?: number;
  disabled?: boolean;
  unit?: string;
  suggestions?: number[];
  onCommit: (value: number) => void;
};

/** Keep partial edits local. Only a valid number can reach a preference or filter. */
export function NumberField({label, value, min, max, step = 1, disabled, unit, suggestions, onCommit}: NumberFieldProps) {
  const [draft, setDraft] = useState<string>();
  const list = useId();
  useEffect(() => { setDraft(undefined); }, [value, disabled]);
  function commit(input: HTMLInputElement) {
    if (input.validity.badInput || input.value === '') {
      setDraft(undefined);
      return;
    }
    if (!input.reportValidity()) return;
    const next = input.valueAsNumber;
    setDraft(undefined);
    if (next !== value) onCommit(next);
  }
  return <span className="numeric-editor">
    <input type="number" aria-label={label} min={min} max={max} step={step} disabled={disabled}
      value={draft ?? value} required list={suggestions ? list : undefined}
      onChange={event => setDraft(event.currentTarget.value)}
      onBlur={event => commit(event.currentTarget)}
      onKeyDown={event => {
        if (event.key === 'Enter') {
          event.preventDefault();
          commit(event.currentTarget);
        } else if (event.key === 'Escape') {
          event.stopPropagation();
          setDraft(undefined);
        }
      }} />
    {unit && <bdi>{unit}</bdi>}
    {suggestions && <datalist id={list}>
      {suggestions.map(number => <option key={number} value={number}>{number}{unit}</option>)}
    </datalist>}
    {draft !== undefined && <small dir="ltr">{min} – {max}</small>}
  </span>;
}
