type Declaration = {key: string; keywordDependent?: boolean; dependsOn?: string[]};

// Follow the whole cascade, including a dependency hidden behind a default or a missing intermediate value.
export function resetDependents(
  values: Record<string, unknown>, declarations: Declaration[], edited?: string,
) {
  const changed = new Set(edited === undefined
    ? declarations.filter(item => item.keywordDependent).map(item => item.key)
    : [edited]);
  for (const key of changed) {
    if (key !== edited) delete values[key];
    for (const item of declarations) if (item.dependsOn?.includes(key)) changed.add(item.key);
  }
  return values;
}
