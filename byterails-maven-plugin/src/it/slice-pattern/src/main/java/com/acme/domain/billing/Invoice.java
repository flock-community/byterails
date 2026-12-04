package com.acme.domain.billing;

import com.acme.api.sales.SalesApi;
import com.acme.domain.sales.Sale;

public class Invoice {
    private SalesApi allowedThroughExport;
    private Sale notAllowed;
}
