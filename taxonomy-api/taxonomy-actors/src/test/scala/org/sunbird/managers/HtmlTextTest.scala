package org.sunbird.managers

import org.scalatest.{FlatSpec, Matchers}

class HtmlTextTest extends FlatSpec with Matchers {

  "HtmlText.decode" should "turn the sanitizer's entities back into the characters an admin typed" in {
    HtmlText.decode("Communication &amp; Ethics") shouldBe "Communication & Ethics"
    HtmlText.decode("&lt;b&gt; &quot;x&quot; &apos;y&apos;") shouldBe "<b> \"x\" 'y'"
    HtmlText.decode("Tom&#39;s &#34;A&#34; &#43;1 &#x40;home") shouldBe "Tom's \"A\" +1 @home"
  }

  it should "decode one level only, so an escaped entity stays what was typed" in {
    HtmlText.decode("&amp;lt;") shouldBe "&lt;"
  }

  it should "leave plain text, bare ampersands and unknown or invalid entities untouched" in {
    HtmlText.decode("Fish & Chips") shouldBe "Fish & Chips"
    HtmlText.decode("&nbsp; &bogus; &#0; &#99999999;") shouldBe "&nbsp; &bogus; &#0; &#99999999;"
    HtmlText.decode("") shouldBe ""
    HtmlText.decode(null) shouldBe null
  }
}
