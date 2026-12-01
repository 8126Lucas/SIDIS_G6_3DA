package com.sidis.aircraftservice.Aircraft.domain;

public class InstalledComponent {
    private String serialNumber;
    private String partNumber;
    private String status;


    protected InstalledComponent() {}

    public InstalledComponent(String serialNumber, String partNumber, String status) {
        this.serialNumber = serialNumber;
        this.partNumber = partNumber;
        this.status = status;
    }

    public String getSerialNumber() {
        return serialNumber;
    }

    public void setSerialNumber(String serialNumber) {
        this.serialNumber = serialNumber;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getPartNumber() {
        return partNumber;
    }

    public void setPartNumber(String partNumber) {
        this.partNumber = partNumber;
    }
}