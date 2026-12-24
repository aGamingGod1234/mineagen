/** craft or smelt read as an order from the bag (plain-meaning-repairs.mjs): it goes nowhere, so nothing that prepares or judges a trip applies to it. */
export const madeFromBag = (tool) => tool?.arguments?.more !== undefined;
