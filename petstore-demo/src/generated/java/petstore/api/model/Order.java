package petstore.api.model;

@javax.annotation.processing.Generated(date = "2026-11-02T16:43:32.1269896", value = "io.github.potjerodekool.openapi.common.generate.model.ModelsGenerator")
public class Order{

    public Order() {
    }

    public Order(
        long id,long petId,int quantity,java.time.OffsetDateTime shipDate,petstore.api.model.Order.Status status,java.lang.Boolean complete) {
        this.id = id; 
        this.petId = petId; 
        this.quantity = quantity; 
        this.shipDate = shipDate; 
        this.status = status; 
        this.complete = complete; 
    }

    @com.fasterxml.jackson.annotation.JsonProperty(value = "id")

    private long id;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "petId")

    private long petId;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "quantity")

    private int quantity;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "shipDate")

    private java.time.OffsetDateTime shipDate;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "status")

    private petstore.api.model.Order.Status status;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "complete")

    private java.lang.Boolean complete;
    public long getId() {
        return this.id;
    }
    public long getPetId() {
        return this.petId;
    }
    public int getQuantity() {
        return this.quantity;
    }
    public java.time.OffsetDateTime getShipDate() {
        return this.shipDate;
    }
    public petstore.api.model.Order.Status getStatus() {
        return this.status;
    }
    public java.lang.Boolean getComplete() {
        return this.complete;
    }
    public void setId(final long id) {
        this.id = id;
    }
    public void setPetId(final long petId) {
        this.petId = petId;
    }
    public void setQuantity(final int quantity) {
        this.quantity = quantity;
    }
    public void setShipDate(final java.time.OffsetDateTime shipDate) {
        this.shipDate = shipDate;
    }
    public void setStatus(final petstore.api.model.Order.Status status) {
        this.status = status;
    }
    public void setComplete(final java.lang.Boolean complete) {
        this.complete = complete;
    }
    public
     Order id(final long id) {
        this.id = id;
        return  this;
    }
    public
     Order petId(final long petId) {
        this.petId = petId;
        return  this;
    }
    public
     Order quantity(final int quantity) {
        this.quantity = quantity;
        return  this;
    }
    public
     Order shipDate(final java.time.OffsetDateTime shipDate) {
        this.shipDate = shipDate;
        return  this;
    }
    public
     Order status(final petstore.api.model.Order.Status status) {
        this.status = status;
        return  this;
    }
    public
     Order complete(final java.lang.Boolean complete) {
        this.complete = complete;
        return  this;
    }
    public enum Status{

        placed,
        approved,
        delivered
    }
}