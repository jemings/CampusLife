package campuslife.android.ui

import campuslife.wire.ItemKind
import campuslife.wire.wireJson
import java.io.File
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** #64 decision 10: the categories offered are the contract's examples, each with a name the user reads. */
class CategoriesTest {
    @Test
    fun `the categories offered for each kind are the examples its fields schema lists, and each has a name`() {
        val fields = File(System.getProperty("campuslife.contract.schemas")!!, "item/fields")
        val listed = fields.listFiles()!!.sortedBy { it.name }.mapNotNull { file ->
            val category = wireJson.parseToJsonElement(file.readText()).jsonObject["properties"]?.jsonObject?.get("category")
            category?.let { ItemKind(file.nameWithoutExtension) to it.jsonObject.getValue("examples").jsonArray.map { slug -> slug.jsonPrimitive.content } }
        }.toMap()

        assertEquals(listed, Categories.EXAMPLES)
        for (slug in listed.values.flatten()) assertNotNull(slug, Categories.name(slug))
    }

    @Test
    fun `a kind without examples, or none, is offered every example once`() {
        val every = Categories.EXAMPLES.values.flatten().distinct()

        assertEquals(every, Categories.choices(null))
        assertEquals(every, Categories.choices(ItemKind.NOTE))
        assertEquals(Categories.EXAMPLES.getValue(ItemKind.EVENT), Categories.choices(ItemKind.EVENT))
    }
}
