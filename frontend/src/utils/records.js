// Lists the attributes of a record together with those of the entities nested in it,
// e.g. [["orderDate", "2025-04-12"], ["OrderItem 1 > Product 1 > name", "Ibuprofen"]]
export const flattenRecord = (record, prefix = "") => {
  const attributes = Object.entries(record.properties).map(([name, value]) => [
    `${prefix}${name}`,
    value,
  ]);
  const counts = {};
  (record.nested || []).forEach((child) => {
    counts[child.type] = (counts[child.type] || 0) + 1;
    attributes.push(
      ...flattenRecord(child, `${prefix}${child.type} ${counts[child.type]} > `)
    );
  });
  return attributes;
};
