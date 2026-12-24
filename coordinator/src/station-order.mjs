/** Whether a call is do_step enchant or brew: they run as an obtain, but fetch no item and are none of its trips. */
export const isStationOrder = (tool) => tool?.arguments?.enchant !== undefined || tool?.arguments?.brew !== undefined;
