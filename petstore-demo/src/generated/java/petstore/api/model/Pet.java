package petstore.api.model;

@javax.annotation.processing.Generated(date = "2026-11-02T16:43:32.0835799", value = "io.github.potjerodekool.openapi.common.generate.model.ModelsGenerator")
public class Pet{

    public Pet() {
    }

    public Pet(
        long id,petstore.api.model.Category category,java.lang.String name,java.util.List
         <java.lang.String>
         photoUrls,java.util.List
         <petstore.api.model.Tag>
         tags,petstore.api.model.Pet.Status status) {
        this.id = id; 
        this.category = category; 
        this.name = name; 
        this.photoUrls = photoUrls; 
        this.tags = tags; 
        this.status = status; 
    }

    @com.fasterxml.jackson.annotation.JsonProperty(value = "id")

    private long id;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "category")

    private petstore.api.model.Category category;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "name")

    private java.lang.String name;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "photoUrls")

    private java.util.List
     <java.lang.String>
     photoUrls;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "tags")

    private java.util.List
     <petstore.api.model.Tag>
     tags;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "status")

    private petstore.api.model.Pet.Status status;
    public long getId() {
        return this.id;
    }
    public petstore.api.model.Category getCategory() {
        return this.category;
    }
    public java.lang.String getName() {
        return this.name;
    }
    public java.util.List
     <java.lang.String>
     getPhotoUrls() {
        return this.photoUrls;
    }
    public java.util.List
     <petstore.api.model.Tag>
     getTags() {
        return this.tags;
    }
    public petstore.api.model.Pet.Status getStatus() {
        return this.status;
    }
    public void setId(final long id) {
        this.id = id;
    }
    public void setCategory(final petstore.api.model.Category category) {
        this.category = category;
    }
    public void setName(final java.lang.String name) {
        this.name = name;
    }
    public void setPhotoUrls(final java.util.List
     <java.lang.String>
     photoUrls) {
        this.photoUrls = photoUrls;
    }
    public void setTags(final java.util.List
     <petstore.api.model.Tag>
     tags) {
        this.tags = tags;
    }
    public void setStatus(final petstore.api.model.Pet.Status status) {
        this.status = status;
    }
    public
     Pet id(final long id) {
        this.id = id;
        return  this;
    }
    public
     Pet category(final petstore.api.model.Category category) {
        this.category = category;
        return  this;
    }
    public
     Pet name(final java.lang.String name) {
        this.name = name;
        return  this;
    }
    public
     Pet photoUrls(final java.util.List
     <java.lang.String>
     photoUrls) {
        this.photoUrls = photoUrls;
        return  this;
    }
    public
     Pet tags(final java.util.List
     <petstore.api.model.Tag>
     tags) {
        this.tags = tags;
        return  this;
    }
    public
     Pet status(final petstore.api.model.Pet.Status status) {
        this.status = status;
        return  this;
    }
    public enum Status{

        available,
        pending,
        sold
    }
}