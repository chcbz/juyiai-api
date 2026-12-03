package cn.jia.economy.task;

import cn.jia.economy.service.EconomyScope;
/** Read-only publication preflight. Does not authorize a payer or reserve any funds. */
public interface FixedOfferAvailability { boolean available(EconomyScope scope); }
